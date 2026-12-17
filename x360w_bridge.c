/*
 * x360w_bridge.c - Bridge up to 4 Bluetooth Xbox controllers (/dev/input/event*)
 * to a single emulated Microsoft Xbox 360 Wireless Receiver (045e:0719) over
 * Linux USB FunctionFS (v1, tailored for Nexus 5 / Qualcomm MSM8974 kernel 3.4).
 *
 * Also supports live control from the companion Android app:
 *   - Writes atomic status snapshot to /data/local/tmp/x360w_status.txt
 *   - Loads slot MAC assignments from /data/local/x360w/slots.conf
 *   - Loads deadzone=N from /data/local/x360w/config.conf
 *   - Reloads config/slots on SIGHUP (and re-sends presence if /data/local/tmp/x360w_ping exists)
 */

#define _GNU_SOURCE
#include <ctype.h>
#include <dirent.h>
#include <endian.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <linux/usb/ch9.h>
#include <linux/usb/functionfs.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/inotify.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/vfs.h>
#include <time.h>
#include <unistd.h>

#define MAX_SLOTS 4
#define NUM_INTERFACES 7
#define X360W_PKT_LEN 29
#define X360W_MAX_PKT 32
#define PRESENCE_RETRY_FIRST_MS 500
#define PRESENCE_RETRY_MS 1000
#define PRESENCE_MAX_RETRIES 4
#define PRESENCE_SETTLE_MS 20
#define DETACH_GRACE_MS 25000
#define SCAN_INTERVAL_MS 250
#define SCAN_FALLBACK_MS 3000
#define SCAN_RETRY_MS 100
#define MAX_IGNORED_DEVS 32
#define STATUS_MIN_INTERVAL_MS 50
#define ENABLE_SETTLE_MS 40
#define EP0_READ_SLICE_MS 500
#define IN_WRITE_TIMEOUT_MS 200
#define TX_MIN_GAP_MS 2
#define BTN_MIN_INTERVAL_MS 8
#define ANALOG_MIN_INTERVAL_MS 16
#define OUT_READ_SLICE_MS 30
#define OUT_READ_SLICE_IDLE_MS 100
#define WAKELOCK_NAME "x360w_bridge"
#define TMPFS_MAGIC_VAL 0x01021994U

#define STATUS_PATH "/data/local/tmp/x360w_status.txt"
#define STATUS_TMP_PATH "/data/local/tmp/x360w_status.txt.tmp"
#define STATUS_TMPFS_PATH "/dev/.x360w_status.txt"
#define STATUS_TMPFS_TMP "/dev/.x360w_status.txt.tmp"
#define PING_PATH "/data/local/tmp/x360w_ping"
#define SLOTS_CONF_PATH "/data/local/x360w/slots.conf"
#define CONFIG_CONF_PATH "/data/local/x360w/config.conf"

#define BIT_TEST(bit, arr) ((arr)[(bit) / (sizeof((arr)[0]) * 8)] & \
                            ((__typeof__((arr)[0]))1 << ((bit) % (sizeof((arr)[0]) * 8))))

#ifndef BTN_DPAD_UP
#define BTN_DPAD_UP    0x220
#define BTN_DPAD_DOWN  0x221
#define BTN_DPAD_LEFT  0x222
#define BTN_DPAD_RIGHT 0x223
#endif

#ifndef sigev_notify_thread_id
#define sigev_notify_thread_id _sigev_un._tid
#endif

static volatile sig_atomic_t g_stop = 0;
static volatile sig_atomic_t g_reload = 0;
static bool g_verbose = false;
static bool g_grab = true;
static volatile int g_deadzone = 2500;
static const char *g_ffs_dir = "/dev/usb-ffs/adb";
static volatile sig_atomic_t g_status_dirty = 1;
static volatile sig_atomic_t g_status_urgent = 1;
static uint64_t g_last_status_ms = 0;
static uint64_t g_last_activity_ms = 0;
static uint64_t g_start_ms = 0;
static const char *g_status_path = STATUS_PATH;
static const char *g_status_tmp = STATUS_TMP_PATH;
static bool g_status_is_tmpfs = false;
static uint64_t g_main_max_ms = 0;
static uint64_t g_main_stall_logs = 0;
static uint64_t g_scan_cnt = 0;
static uint64_t g_scan_max_us = 0;
static uint64_t g_stat_max_us = 0;

struct ignored_dev {
    char name[32];
    ino_t ino;
    dev_t rdev;
    bool seen;
    bool used;
};
static struct ignored_dev g_ignored[MAX_IGNORED_DEVS];

static void on_term(int sig) { (void)sig; g_stop = 1; }
static void on_hup(int sig) { (void)sig; g_reload = 1; }
static void on_wake(int sig) { (void)sig; }

static uint64_t now_us(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000ULL + (uint64_t)(ts.tv_nsec / 1000L);
}

static uint64_t now_ms(void) {
    return now_us() / 1000ULL;
}

#define LOG_TS_FMT "[+%llu.%03llus]"

static void wakelock_set(bool acquire) {
    const char *p = acquire ? "/sys/power/wake_lock" : "/sys/power/wake_unlock";
    int fd = open(p, O_WRONLY);
    if (fd >= 0) {
        (void)write(fd, WAKELOCK_NAME, sizeof(WAKELOCK_NAME) - 1);
        close(fd);
    }
}

static int create_thread_timer(timer_t *out, int signo) {
    struct sigevent sev;
    memset(&sev, 0, sizeof(sev));
    sev.sigev_notify = SIGEV_THREAD_ID;
    sev.sigev_signo = signo;
    sev.sigev_notify_thread_id = (pid_t)syscall(SYS_gettid);
    return timer_create(CLOCK_MONOTONIC, &sev, out);
}

static void arm_timer_ms(timer_t t, int ms) {
    struct itimerspec its;
    memset(&its, 0, sizeof(its));
    if (ms > 0) {
        its.it_value.tv_sec = ms / 1000;
        its.it_value.tv_nsec = (long)(ms % 1000) * 1000000L;
    }
    timer_settime(t, 0, &its, NULL);
}

static void format_bt_mac(const char *uniq, char *out, size_t out_sz) {
    unsigned int b[6];
    if (sscanf(uniq, "%2x:%2x:%2x:%2x:%2x:%2x",
               &b[0], &b[1], &b[2], &b[3], &b[4], &b[5]) == 6) {
        /* Linux 3.4 uhid reverses BT BD_ADDR byte order in EVIOCGUNIQ */
        snprintf(out, out_sz, "%02X:%02X:%02X:%02X:%02X:%02X",
                 b[5], b[4], b[3], b[2], b[1], b[0]);
    } else {
        snprintf(out, out_sz, "%s", uniq);
    }
}

static void sanitize_field(const char *in, char *out, size_t out_sz) {
    size_t j = 0;
    for (size_t i = 0; in[i] != '\0' && j + 1 < out_sz; i++) {
        char c = in[i];
        out[j++] = (c == '|' || c == '\n' || c == '\r') ? ' ' : c;
    }
    out[j] = '\0';
}

/* ---------- USB FunctionFS v1 descriptors ---------- */

struct if_descs {
    struct usb_interface_descriptor intf;
    struct usb_endpoint_descriptor_no_audio ep_in;
    struct usb_endpoint_descriptor_no_audio ep_out;
} __attribute__((packed));

static int ffs_write_descriptors(int ep0) {
    struct {
        struct usb_functionfs_descs_head hdr;
        struct if_descs fs[NUM_INTERFACES];
        struct if_descs hs[NUM_INTERFACES];
    } __attribute__((packed)) d;

    memset(&d, 0, sizeof(d));
    d.hdr.magic = htole32(FUNCTIONFS_DESCRIPTORS_MAGIC);
    d.hdr.length = htole32(sizeof(d));
    d.hdr.fs_count = htole32(NUM_INTERFACES * 3);
    d.hdr.hs_count = htole32(NUM_INTERFACES * 3);

    for (int i = 0; i < NUM_INTERFACES; i++) {
        uint8_t proto = (i % 2 == 0) ? 0x81 : 0x82;
        uint8_t log_in = (uint8_t)(i * 2 + 1);
        uint8_t log_out = (uint8_t)(i * 2 + 2);

        d.fs[i].intf.bLength = sizeof(d.fs[i].intf);
        d.fs[i].intf.bDescriptorType = USB_DT_INTERFACE;
        d.fs[i].intf.bInterfaceNumber = (uint8_t)i;
        d.fs[i].intf.bAlternateSetting = 0;
        d.fs[i].intf.bNumEndpoints = 2;
        d.fs[i].intf.bInterfaceClass = 0xFF;
        d.fs[i].intf.bInterfaceSubClass = 0x5D;
        d.fs[i].intf.bInterfaceProtocol = proto;
        d.fs[i].intf.iInterface = 1;

        d.fs[i].ep_in.bLength = sizeof(d.fs[i].ep_in);
        d.fs[i].ep_in.bDescriptorType = USB_DT_ENDPOINT;
        d.fs[i].ep_in.bEndpointAddress = (uint8_t)(log_in | USB_DIR_IN);
        d.fs[i].ep_in.bmAttributes = USB_ENDPOINT_XFER_INT;
        d.fs[i].ep_in.wMaxPacketSize = htole16(X360W_MAX_PKT);
        d.fs[i].ep_in.bInterval = (proto == 0x81) ? 4 : 2;

        d.fs[i].ep_out.bLength = sizeof(d.fs[i].ep_out);
        d.fs[i].ep_out.bDescriptorType = USB_DT_ENDPOINT;
        d.fs[i].ep_out.bEndpointAddress = (uint8_t)(log_out | USB_DIR_OUT);
        d.fs[i].ep_out.bmAttributes = USB_ENDPOINT_XFER_INT;
        d.fs[i].ep_out.wMaxPacketSize = htole16(X360W_MAX_PKT);
        d.fs[i].ep_out.bInterval = (proto == 0x81) ? 8 : 2;

        d.hs[i] = d.fs[i];
        d.hs[i].ep_in.bInterval = 5;                        /* 2 ms (HS) */
        d.hs[i].ep_out.bInterval = (proto == 0x81) ? 7 : 5; /* 8 ms / 2 ms */
    }

    ssize_t r = write(ep0, &d, sizeof(d));
    if (r != (ssize_t)sizeof(d)) {
        fprintf(stderr, "ffs write descriptors failed: %zd (%s)\n", r, strerror(errno));
        return -1;
    }

    static const struct {
        struct usb_functionfs_strings_head hdr;
        struct {
            __le16 code;
            char str1[sizeof("Xbox 360 Wireless Receiver")];
        } __attribute__((packed)) lang0;
    } __attribute__((packed)) s = {
        .hdr = {
            .magic = htole32(FUNCTIONFS_STRINGS_MAGIC),
            .length = htole32(sizeof(s)),
            .str_count = htole32(1),
            .lang_count = htole32(1),
        },
        .lang0 = {
            .code = htole16(0x0409),
            .str1 = "Xbox 360 Wireless Receiver",
        },
    };

    r = write(ep0, &s, sizeof(s));
    if (r != (ssize_t)sizeof(s)) {
        fprintf(stderr, "ffs write strings failed: %zd (%s)\n", r, strerror(errno));
        return -1;
    }
    return 0;
}

/* ---------- Controller state & X360W slots ---------- */

struct axis_info {
    int32_t min;
    int32_t max;
    bool present;
};

struct pad_state {
    uint8_t btn0; /* D-Up, D-Down, D-Left, D-Right, Start, Back, L3, R3 */
    uint8_t btn1; /* LB, RB, Xbox, (unused), A, B, X, Y */
    uint8_t tl;
    uint8_t tr;
    int16_t lx;
    int16_t ly;
    int16_t rx;
    int16_t ry;
    int8_t hat_x;
    int8_t hat_y;
    uint8_t dpad_key_mask;
    uint16_t last_key;
    int8_t last_key_val;
    int16_t raw_lx;
    int16_t raw_ly;
    int16_t raw_rx;
    int16_t raw_ry;
};

struct slot {
    int id;

    /* Owned by main (evdev) loop */
    int ev_fd;
    char ev_path[64];
    char dev_name[128];
    char vidpid[16];
    char uniq[64];       /* Raw EVIOCGUNIQ (used for matching & slots.conf) */
    char mac_disp[64];   /* Display MAC (reversed byte order for BT uhid) */
    bool has_uniq;
    bool has_rx_ry;
    bool ev_mono_clock;
    uint64_t last_mid_ev_ms;
    int16_t prev_raw_lx, prev_raw_ly, prev_raw_rx, prev_raw_ry;
    bool has_prev_raw;
    uint64_t stick_ev;
    uint64_t stick_dt_hist[5]; /* <12, 12-25, 25-50, 50-100, 100-500 ms */
    uint64_t bt_gap_logs;
    struct axis_info ax[ABS_CNT];
    struct pad_state st;

    /* Protected by g_usb_mu */
    bool connected;      /* Real BT/USB evdev device attached */
    bool usb_present;    /* Virtual 360W slot currently reported as 08 80 to host */
    uint64_t detach_at;  /* Monotonic ms to emit 08 00 after DETACH_GRACE_MS */
    bool host_acked;     /* Host sent 00 00 08 4x LED packet since last 08 80 */
    uint8_t led_cmd;     /* Last 0x4x LED byte received from host */
    bool presence_dirty;
    int presence_retries_left;
    uint64_t presence_retry_at;
    bool report_dirty;
    bool btn_dirty;      /* Queued report changes buttons/dpad (bypass 16ms analog pace) */
    uint64_t dirty_since;
    uint64_t next_tx_at;
    uint64_t next_btn_at;
    uint64_t next_analog_at;
    uint8_t report[X360W_PKT_LEN];
    bool has_sent;
    uint8_t last_sent[X360W_PKT_LEN];
    uint64_t ev_cnt;
    uint64_t drop_jitter;
    uint64_t bt_burst;
    uint64_t ev_age_max_ms;
    uint64_t ev_age_gt20;
    uint64_t bt_gap_gt60;
    uint64_t bt_gap_max_ms;
    uint64_t tx_ok;
    uint64_t tx_btn;
    uint64_t tx_sum_ms;
    uint64_t tx_max_ms;
    uint64_t q_max_ms;
    uint64_t btn_q_max_ms;
    uint64_t tx_gt20;
    uint64_t tx_eintr;
    uint64_t tx_err;
};

static struct slot g_slots[MAX_SLOTS];
static char g_pinned_uniq[MAX_SLOTS][64];
static pthread_mutex_t g_usb_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_usb_cv;
static bool g_usb_enabled = false;
static uint32_t g_usb_gen = 0;
static uint64_t g_usb_enabled_ms = 0;

static void mark_status(bool urgent) {
    g_status_dirty = true;
    if (urgent) g_status_urgent = true;
}

static void touch_activity_locked(void) {
    g_last_activity_ms = now_ms();
}

static void touch_activity(void) {
    pthread_mutex_lock(&g_usb_mu);
    g_last_activity_ms = now_ms();
    pthread_mutex_unlock(&g_usb_mu);
}

static void init_status_storage(void) {
    struct statfs sfs;
    if (access("/dev", W_OK | X_OK) == 0 && statfs("/dev", &sfs) == 0 &&
        (uint64_t)sfs.f_type == (uint64_t)TMPFS_MAGIC_VAL) {
        g_status_path = STATUS_TMPFS_PATH;
        g_status_tmp = STATUS_TMPFS_TMP;
        g_status_is_tmpfs = true;
    } else {
        g_status_path = STATUS_PATH;
        g_status_tmp = STATUS_TMP_PATH;
        g_status_is_tmpfs = false;
    }
}

static void flush_status_if_due(bool force) {
    uint64_t t = now_ms();
    bool periodic = (t - g_last_status_ms) >= 1000;
    if (!force && !g_status_dirty && !periodic) return;
    if (!force && !g_status_urgent && !periodic && (t - g_last_status_ms) < STATUS_MIN_INTERVAL_MS) return;

    uint64_t t0_us = now_us();
    char buf[2048];
    int pos = 0;

    pthread_mutex_lock(&g_usb_mu);
    bool usb_en = g_usb_enabled;
    int dz = g_deadzone;
    uint64_t idle_sec = (t > g_last_activity_ms) ? ((t - g_last_activity_ms) / 1000ULL) : 0ULL;
    pos += snprintf(buf + pos, sizeof(buf) - (size_t)pos,
                    "usb=%d\ndeadzone=%d\ngrab=%d\nverbose=%d\nidle_sec=%llu\n",
                    usb_en ? 1 : 0, dz, g_grab ? 1 : 0, g_verbose ? 1 : 0,
                    (unsigned long long)idle_sec);
    for (int i = 0; i < MAX_SLOTS && pos < (int)sizeof(buf) - 1; i++) {
        struct slot *s = &g_slots[i];
        uint8_t b0 = (uint8_t)((s->st.btn0 & 0xF0) | s->st.dpad_key_mask);
        if (s->st.hat_y < 0) b0 |= 0x01;
        if (s->st.hat_y > 0) b0 |= 0x02;
        if (s->st.hat_x < 0) b0 |= 0x04;
        if (s->st.hat_x > 0) b0 |= 0x08;
        int w = snprintf(buf + pos, sizeof(buf) - (size_t)pos,
                         "slot=%d|%d|%s|%s|%s|%s|%s|%u|%u|%u|%u|%u|%d|%d|%d|%d|%d|%d|%u|%d\n",
                         i, s->connected ? 1 : 0,
                         s->connected ? s->ev_path : "",
                         s->has_uniq ? s->mac_disp : "",
                         s->has_uniq ? s->uniq : "",
                         s->connected ? s->vidpid : "",
                         s->connected ? s->dev_name : "",
                         (unsigned)s->led_cmd,
                         (unsigned)b0, (unsigned)s->st.btn1,
                         (unsigned)s->st.tl, (unsigned)s->st.tr,
                         (int)s->st.lx, (int)s->st.ly,
                         (int)s->st.rx, (int)s->st.ry,
                         (int)s->st.hat_x, (int)s->st.hat_y,
                         (unsigned)s->st.last_key, (int)s->st.last_key_val);
        if (w > 0) {
            if (pos + w >= (int)sizeof(buf)) pos = (int)sizeof(buf) - 1;
            else pos += w;
        }
    }
    pthread_mutex_unlock(&g_usb_mu);

    int fd = open(g_status_tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) return;
    if (pos > 0) (void)write(fd, buf, (size_t)pos);
    (void)fchmod(fd, 0644);
    close(fd);
    rename(g_status_tmp, g_status_path);
    uint64_t dt_us = now_us() - t0_us;
    if (dt_us > g_stat_max_us) g_stat_max_us = dt_us;
    g_status_dirty = false;
    g_status_urgent = false;
    g_last_status_ms = t;
}

static int16_t apply_deadzone(int16_t v) {
    int dz = g_deadzone;
    if (dz > 0 && v > -dz && v < dz) return 0;
    return v;
}

static int16_t scale_stick_raw(int32_t val, const struct axis_info *ai, bool invert) {
    int64_t lo = ai->present ? ai->min : 0;
    int64_t hi = ai->present ? ai->max : 65535;
    if (hi <= lo) return 0;
    if (val < lo) val = (int32_t)lo;
    if (val > hi) val = (int32_t)hi;
    int64_t scaled = ((int64_t)(val - lo) * 65535LL) / (hi - lo) - 32768LL;
    if (invert) {
        scaled = -scaled - 1;
        if (scaled > 32767) scaled = 32767;
        if (scaled < -32768) scaled = -32768;
    }
    return (int16_t)scaled;
}

static uint8_t scale_trigger(int32_t val, const struct axis_info *ai) {
    int64_t lo = ai->present ? ai->min : 0;
    int64_t hi = ai->present ? ai->max : 1023;
    if (hi <= lo) return 0;
    if (val < lo) val = (int32_t)lo;
    if (val > hi) val = (int32_t)hi;
    return (uint8_t)(((int64_t)(val - lo) * 255LL) / (hi - lo));
}

static void pack_report(const struct pad_state *st, uint8_t out[X360W_PKT_LEN]) {
    memset(out, 0, X360W_PKT_LEN);
    out[0] = 0x00;
    out[1] = 0x01;
    out[2] = 0x00;
    out[3] = 0xF0;
    out[4] = 0x00;
    out[5] = 0x13;

    uint8_t b0 = (uint8_t)((st->btn0 & 0xF0) | st->dpad_key_mask);
    if (st->hat_y < 0) b0 |= 0x01;
    if (st->hat_y > 0) b0 |= 0x02;
    if (st->hat_x < 0) b0 |= 0x04;
    if (st->hat_x > 0) b0 |= 0x08;
    out[6] = b0;
    out[7] = st->btn1;
    out[8] = st->tl;
    out[9] = st->tr;

    uint16_t lx = htole16((uint16_t)st->lx);
    uint16_t ly = htole16((uint16_t)st->ly);
    uint16_t rx = htole16((uint16_t)st->rx);
    uint16_t ry = htole16((uint16_t)st->ry);
    memcpy(out + 10, &lx, 2);
    memcpy(out + 12, &ly, 2);
    memcpy(out + 14, &rx, 2);
    memcpy(out + 16, &ry, 2);
}

static int16_t pkt_i16(const uint8_t p[X360W_PKT_LEN], int off) {
    return (int16_t)((uint16_t)p[off] | ((uint16_t)p[off + 1] << 8));
}

static bool buttons_changed(const uint8_t a[X360W_PKT_LEN], const uint8_t b[X360W_PKT_LEN]) {
    return a[6] != b[6] || a[7] != b[7];
}

/* PS3xPAD keeps only the high byte of each little-endian 16-bit stick axis (8-bit DS3 range). */
static bool axis_changed_ps3(const uint8_t a[X360W_PKT_LEN], const uint8_t b[X360W_PKT_LEN], int off) {
    int16_t va = pkt_i16(a, off);
    int16_t vb = pkt_i16(b, off);
    if ((va == 0) != (vb == 0)) return true;
    if ((va >= 32512) != (vb >= 32512)) return true;
    if ((va <= -32512) != (vb <= -32512)) return true;
    if (a[off + 1] == b[off + 1]) return false;
    return abs((int)va - (int)vb) >= 256;
}

static bool trig_changed_ps3(uint8_t a, uint8_t b) {
    if ((a == 0) != (b == 0)) return true;
    if ((a == 255) != (b == 255)) return true;
    return abs((int)a - (int)b) >= 2;
}

static bool report_changed_ps3(const uint8_t a[X360W_PKT_LEN], const uint8_t b[X360W_PKT_LEN]) {
    if (buttons_changed(a, b)) return true;
    if (trig_changed_ps3(a[8], b[8]) || trig_changed_ps3(a[9], b[9])) return true;
    return axis_changed_ps3(a, b, 10) || axis_changed_ps3(a, b, 12) ||
           axis_changed_ps3(a, b, 14) || axis_changed_ps3(a, b, 16);
}

static bool has_meaningful_change(const uint8_t a[X360W_PKT_LEN], const uint8_t b[X360W_PKT_LEN]) {
    if (buttons_changed(a, b)) return true; /* buttons / dpad */
    if (abs((int)a[8] - (int)b[8]) > 10 || abs((int)a[9] - (int)b[9]) > 10) return true; /* triggers */
    for (int off = 10; off <= 16; off += 2) {
        if (abs((int)pkt_i16(a, off) - (int)pkt_i16(b, off)) > 512) return true;
    }
    return false;
}

static void slot_push_report(struct slot *s, bool urgent_status) {
    uint8_t pkt[X360W_PKT_LEN];
    pack_report(&s->st, pkt);
    uint64_t now = now_ms();
    bool active = false;
    pthread_mutex_lock(&g_usb_mu);
    bool ps3_chg = !s->has_sent || report_changed_ps3(s->last_sent, pkt);
    bool btn_chg = !s->has_sent || buttons_changed(s->last_sent, pkt) || buttons_changed(s->report, pkt);
    if (!ps3_chg) {
        if (s->report_dirty && !s->btn_dirty) {
            s->report_dirty = false;
            s->dirty_since = 0;
        }
        memcpy(s->report, pkt, X360W_PKT_LEN);
        s->drop_jitter++;
    } else {
        if (memcmp(s->report, pkt, X360W_PKT_LEN) != 0) {
            active = has_meaningful_change(s->report, pkt);
            memcpy(s->report, pkt, X360W_PKT_LEN);
        }
        if (!s->report_dirty) s->dirty_since = now;
        s->report_dirty = true;
        if (btn_chg) s->btn_dirty = true;
        pthread_cond_broadcast(&g_usb_cv);
    }
    if (active || urgent_status) touch_activity_locked();
    pthread_mutex_unlock(&g_usb_mu);
    mark_status(urgent_status);
}

static void slot_set_connected(struct slot *s, bool conn, bool immediate) {
    uint8_t pkt[X360W_PKT_LEN];
    pack_report(&s->st, pkt);
    uint64_t now = now_ms();
    pthread_mutex_lock(&g_usb_mu);
    s->connected = conn;
    if (conn) {
        bool was_present = s->usb_present;
        s->usb_present = true;
        s->detach_at = 0;
        s->presence_dirty = true;
        if (!was_present) {
            s->host_acked = false;
            s->led_cmd = 0;
            s->presence_retries_left = PRESENCE_MAX_RETRIES;
            s->presence_retry_at = now + PRESENCE_RETRY_FIRST_MS;
        } else {
            /* Reconnected inside grace window: send 1 safety 08 80, keep instant input */
            s->presence_retries_left = 0;
        }
        memcpy(s->report, pkt, X360W_PKT_LEN);
        s->has_sent = false;
        s->report_dirty = true;
        s->btn_dirty = true;
        s->dirty_since = now;
        s->next_tx_at = 0;
        s->next_btn_at = 0;
        s->next_analog_at = 0;
    } else if (!immediate && s->usb_present) {
        /* Brief grace period: send neutral report immediately, defer 08 00 unregister */
        s->detach_at = now + DETACH_GRACE_MS;
        s->presence_retries_left = 0;
        memcpy(s->report, pkt, X360W_PKT_LEN);
        s->has_sent = false;
        s->report_dirty = true;
        s->btn_dirty = true;
        s->dirty_since = now;
        s->next_tx_at = 0;
        s->next_btn_at = 0;
        s->next_analog_at = 0;
    } else {
        s->usb_present = false;
        s->detach_at = 0;
        s->host_acked = false;
        s->led_cmd = 0;
        s->presence_retries_left = 0;
        s->presence_dirty = true;
        s->report_dirty = false;
        s->btn_dirty = false;
        s->dirty_since = 0;
        s->has_sent = false;
    }
    pthread_cond_broadcast(&g_usb_cv);
    touch_activity_locked();
    pthread_mutex_unlock(&g_usb_mu);
    mark_status(true);
}

static void usb_set_enabled(bool enabled) {
    uint64_t now = now_ms();
    pthread_mutex_lock(&g_usb_mu);
    g_usb_enabled = enabled;
    g_usb_gen++;
    if (enabled) g_usb_enabled_ms = now;
    if (enabled) {
        for (int i = 0; i < MAX_SLOTS; i++) {
            g_slots[i].next_tx_at = 0;
            g_slots[i].next_btn_at = 0;
            g_slots[i].next_analog_at = 0;
            g_slots[i].detach_at = 0;
            g_slots[i].host_acked = false;
            g_slots[i].led_cmd = 0;
            g_slots[i].has_sent = false;
            g_slots[i].dirty_since = 0;
            if (g_slots[i].connected) {
                g_slots[i].usb_present = true;
                g_slots[i].presence_dirty = true;
                g_slots[i].presence_retries_left = PRESENCE_MAX_RETRIES;
                g_slots[i].presence_retry_at = now + PRESENCE_RETRY_FIRST_MS;
                g_slots[i].report_dirty = true;
                g_slots[i].btn_dirty = true;
            } else {
                g_slots[i].usb_present = false;
                g_slots[i].presence_retries_left = 0;
                g_slots[i].presence_dirty = false;
                g_slots[i].report_dirty = false;
                g_slots[i].btn_dirty = false;
            }
        }
    } else {
        for (int i = 0; i < MAX_SLOTS; i++) {
            g_slots[i].usb_present = false;
            g_slots[i].detach_at = 0;
            g_slots[i].host_acked = false;
            g_slots[i].led_cmd = 0;
            g_slots[i].presence_retries_left = 0;
        }
    }
    pthread_cond_broadcast(&g_usb_cv);
    touch_activity_locked();
    pthread_mutex_unlock(&g_usb_mu);
    mark_status(true);
}

static void close_fd_array(int fds[MAX_SLOTS]) {
    for (int i = 0; i < MAX_SLOTS; i++) {
        if (fds[i] >= 0) {
            close(fds[i]);
            fds[i] = -1;
        }
    }
}

/* ---------- Config & slot pinning ---------- */

static void trim_crlf(char *s) {
    size_t n = strlen(s);
    while (n > 0 && (s[n - 1] == '\n' || s[n - 1] == '\r' || isspace((unsigned char)s[n - 1]))) {
        s[--n] = '\0';
    }
}

static void load_config_file(void) {
    FILE *fp = fopen(CONFIG_CONF_PATH, "r");
    if (!fp) return;
    char line[128];
    while (fgets(line, sizeof(line), fp)) {
        trim_crlf(line);
        if (strncmp(line, "deadzone=", 9) == 0 || strncmp(line, "DEADZONE=", 9) == 0) {
            int v = atoi(line + 9);
            if (v < 0) v = 0;
            if (v > 12000) v = 12000;
            g_deadzone = v;
        }
    }
    fclose(fp);
}

static void load_slots_conf(void) {
    memset(g_pinned_uniq, 0, sizeof(g_pinned_uniq));
    FILE *fp = fopen(SLOTS_CONF_PATH, "r");
    if (!fp) return;
    char line[128];
    while (fgets(line, sizeof(line), fp)) {
        trim_crlf(line);
        if (line[0] < '0' || line[0] >= '0' + MAX_SLOTS || line[1] != '=') continue;
        int idx = line[0] - '0';
        const char *val = line + 2;
        if (val[0] == '\0') continue;
        snprintf(g_pinned_uniq[idx], sizeof(g_pinned_uniq[idx]), "%s", val);
    }
    fclose(fp);
}

/* ---------- Serialized USB IN worker (round-robin) ---------- */

static void *usb_in_thread(void *arg) {
    (void)arg;
    (void)setpriority(PRIO_PROCESS, 0, -15);
    int fds[MAX_SLOTS] = { -1, -1, -1, -1 };
    int err_streak[MAX_SLOTS] = { 0, 0, 0, 0 };
    uint32_t seen_gen = 0;
    int rr = 0;
    timer_t tmr = 0;
    bool has_tmr = (create_thread_timer(&tmr, SIGUSR1) == 0);

    while (!g_stop) {
        int chosen = -1;
        bool send_presence = false;
        bool conn = false;
        bool was_btn = false;
        uint64_t dirty_since = 0;
        uint8_t pkt[X360W_PKT_LEN];
        uint32_t cur_gen = 0;
        bool need_settle = false;

        pthread_mutex_lock(&g_usb_mu);
        while (!g_stop) {
            if (!g_usb_enabled) {
                pthread_cond_wait(&g_usb_cv, &g_usb_mu);
                continue;
            }
            if (g_usb_gen != seen_gen) {
                cur_gen = g_usb_gen;
                need_settle = true;
                break;
            }
            uint64_t t = now_ms();
            uint64_t next_wake = UINT64_MAX;
            for (int k = 0; k < MAX_SLOTS; k++) {
                int i = (rr + k) % MAX_SLOTS;
                struct slot *s = &g_slots[i];
                if (!s->connected && s->usb_present && s->detach_at > 0) {
                    if (t >= s->detach_at) {
                        s->usb_present = false;
                        s->detach_at = 0;
                        s->host_acked = false;
                        s->led_cmd = 0;
                        s->presence_retries_left = 0;
                        s->presence_dirty = true;
                        s->report_dirty = false;
                        s->btn_dirty = false;
                        s->dirty_since = 0;
                        s->has_sent = false;
                        mark_status(true);
                    } else if (s->detach_at < next_wake) {
                        next_wake = s->detach_at;
                    }
                }
                if (s->presence_retries_left > 0 && s->connected && !s->host_acked) {
                    if (t >= s->presence_retry_at) {
                        s->presence_retries_left--;
                        s->presence_dirty = true;
                        s->report_dirty = true;
                        if (s->presence_retries_left > 0) {
                            s->presence_retry_at = t + PRESENCE_RETRY_MS;
                        }
                    } else if (s->presence_retry_at < next_wake) {
                        next_wake = s->presence_retry_at;
                    }
                }
                if (s->presence_dirty) {
                    if (t >= s->next_tx_at) {
                        if (chosen < 0) chosen = i;
                    } else if (s->next_tx_at < next_wake) {
                        next_wake = s->next_tx_at;
                    }
                } else if (s->usb_present && s->report_dirty) {
                    uint64_t pace = s->btn_dirty ? s->next_btn_at : s->next_analog_at;
                    uint64_t ready = (s->next_tx_at > pace) ? s->next_tx_at : pace;
                    if (t >= ready) {
                        if (chosen < 0) chosen = i;
                    } else if (ready < next_wake) {
                        next_wake = ready;
                    }
                }
            }
            if (chosen >= 0) {
                struct slot *s = &g_slots[chosen];
                if (s->presence_dirty) {
                    send_presence = true;
                    conn = s->usb_present;
                    s->presence_dirty = false;
                } else {
                    send_presence = false;
                    was_btn = s->btn_dirty;
                    dirty_since = s->dirty_since;
                    memcpy(pkt, s->report, X360W_PKT_LEN);
                    s->report_dirty = false;
                    s->btn_dirty = false;
                    s->dirty_since = 0;
                }
                rr = (chosen + 1) % MAX_SLOTS;
                cur_gen = g_usb_gen;
                break;
            }
            if (next_wake != UINT64_MAX) {
                struct timespec ts;
                ts.tv_sec = (time_t)(next_wake / 1000ULL);
                ts.tv_nsec = (long)((next_wake % 1000ULL) * 1000000L);
                pthread_cond_timedwait(&g_usb_cv, &g_usb_mu, &ts);
            } else {
                pthread_cond_wait(&g_usb_cv, &g_usb_mu);
            }
        }
        pthread_mutex_unlock(&g_usb_mu);

        if (g_stop) break;

        if (need_settle) {
            close_fd_array(fds);
            memset(err_streak, 0, sizeof(err_streak));
            seen_gen = cur_gen;
            usleep(ENABLE_SETTLE_MS * 1000);
            continue;
        }

        if (fds[chosen] < 0) {
            char p[128];
            snprintf(p, sizeof(p), "%s/ep%d", g_ffs_dir, chosen * 4 + 1);
            fds[chosen] = open(p, O_WRONLY | O_CLOEXEC);
            if (fds[chosen] < 0) {
                fprintf(stderr, "[+%llu.%03llus][slot %d] open %s: %s\n",
                        (unsigned long long)((now_ms() - g_start_ms) / 1000ULL),
                        (unsigned long long)((now_ms() - g_start_ms) % 1000ULL),
                        chosen, p, strerror(errno));
                pthread_mutex_lock(&g_usb_mu);
                if (g_usb_gen == cur_gen) {
                    if (send_presence) g_slots[chosen].presence_dirty = true;
                    else if (g_slots[chosen].usb_present) {
                        g_slots[chosen].report_dirty = true;
                        if (was_btn) g_slots[chosen].btn_dirty = true;
                        if (!g_slots[chosen].dirty_since) g_slots[chosen].dirty_since = dirty_since;
                    }
                    g_slots[chosen].next_tx_at = now_ms() + 100;
                }
                pthread_mutex_unlock(&g_usb_mu);
                continue;
            }
        }

        uint8_t pres[2] = { 0x08, conn ? 0x80 : 0x00 };
        const void *buf = send_presence ? (const void *)pres : (const void *)pkt;
        size_t len = send_presence ? sizeof(pres) : X360W_PKT_LEN;

        uint64_t t_wr0 = now_ms();
        if (has_tmr) arm_timer_ms(tmr, IN_WRITE_TIMEOUT_MS);
        ssize_t r = write(fds[chosen], buf, len);
        int err = errno;
        if (has_tmr) arm_timer_ms(tmr, 0);
        uint64_t t_wr_ms = now_ms() - t_wr0;

        if (r != (ssize_t)len) {
            if (g_stop) break;
            if (r >= 0) err = EIO;
            err_streak[chosen]++;
            bool fatal_ep = (err == ENODEV || err == ESHUTDOWN || err == EIO || err_streak[chosen] >= 3);
            if (fatal_ep) {
                close(fds[chosen]);
                fds[chosen] = -1;
                err_streak[chosen] = 0;
            }
            uint64_t t_now = now_ms();
            uint64_t backoff_ms = (err == ENODEV || err == ESHUTDOWN) ? 80 : 150;
            uint64_t total_fail = 0;
            pthread_mutex_lock(&g_usb_mu);
            if (err == EINTR) g_slots[chosen].tx_eintr++;
            else g_slots[chosen].tx_err++;
            total_fail = g_slots[chosen].tx_eintr + g_slots[chosen].tx_err;
            if (g_usb_gen == cur_gen) {
                if (send_presence) g_slots[chosen].presence_dirty = true;
                else if (g_slots[chosen].usb_present) {
                    g_slots[chosen].report_dirty = true;
                    if (was_btn) g_slots[chosen].btn_dirty = true;
                    if (!g_slots[chosen].dirty_since) g_slots[chosen].dirty_since = dirty_since;
                }
                g_slots[chosen].next_tx_at = t_now + backoff_ms;
            }
            pthread_mutex_unlock(&g_usb_mu);
            if (g_verbose || total_fail <= 10 || (total_fail % 50) == 0) {
                uint64_t dt = t_now - g_start_ms;
                fprintf(stderr, "[+%llu.%03llus][slot %d] IN %s fail r=%zd err=%d (%s)%s [#%llu]\n",
                        (unsigned long long)(dt / 1000ULL), (unsigned long long)(dt % 1000ULL),
                        chosen, send_presence ? "presence" : "report",
                        r, err, strerror(err), fatal_ep ? " -> reopen" : "",
                        (unsigned long long)total_fail);
            }
        } else {
            err_streak[chosen] = 0;
            uint64_t t_now = now_ms();
            pthread_mutex_lock(&g_usb_mu);
            g_slots[chosen].tx_ok++;
            g_slots[chosen].tx_sum_ms += t_wr_ms;
            if (t_wr_ms > g_slots[chosen].tx_max_ms) g_slots[chosen].tx_max_ms = t_wr_ms;
            if (t_wr_ms >= 20) g_slots[chosen].tx_gt20++;
            if (g_usb_gen == cur_gen) {
                if (send_presence) {
                    /* Give PS3xPAD register_ldd_controller time after a fresh 08 80 */
                    g_slots[chosen].next_tx_at = (conn && !g_slots[chosen].host_acked)
                            ? (t_now + PRESENCE_SETTLE_MS) : 0;
                } else {
                    memcpy(g_slots[chosen].last_sent, pkt, X360W_PKT_LEN);
                    g_slots[chosen].has_sent = true;
                    if (was_btn) g_slots[chosen].tx_btn++;
                    if (dirty_since > 0 && t_wr0 > dirty_since) {
                        uint64_t q_ms = t_wr0 - dirty_since;
                        if (q_ms > g_slots[chosen].q_max_ms) g_slots[chosen].q_max_ms = q_ms;
                        if (was_btn && q_ms > g_slots[chosen].btn_q_max_ms) {
                            g_slots[chosen].btn_q_max_ms = q_ms;
                        }
                    }
                    g_slots[chosen].next_tx_at = t_now + TX_MIN_GAP_MS;
                    g_slots[chosen].next_analog_at = t_now + ANALOG_MIN_INTERVAL_MS;
                    if (was_btn) g_slots[chosen].next_btn_at = t_now + BTN_MIN_INTERVAL_MS;
                }
            }
            pthread_mutex_unlock(&g_usb_mu);
            if (send_presence) {
                uint64_t dt = t_now - g_start_ms;
                printf(LOG_TS_FMT "[slot %d] TX presence %02x %02x OK (%llums)\n",
                       (unsigned long long)(dt / 1000ULL), (unsigned long long)(dt % 1000ULL),
                       chosen, pres[0], pres[1], (unsigned long long)t_wr_ms);
            }
        }
    }

    if (has_tmr) timer_delete(tmr);
    close_fd_array(fds);
    return NULL;
}

/* ---------- Time-sliced USB OUT worker ---------- */

static void *usb_out_thread(void *arg) {
    (void)arg;
    (void)setpriority(PRIO_PROCESS, 0, -5);
    int fds[MAX_SLOTS] = { -1, -1, -1, -1 };
    uint32_t seen_gen = 0;
    uint8_t buf[1024];
    timer_t tmr = 0;
    bool has_tmr = (create_thread_timer(&tmr, SIGUSR2) == 0);
    int cur = 0;

    while (!g_stop) {
        uint32_t gen = 0;
        bool enabled = false;
        bool fast_out = false;
        pthread_mutex_lock(&g_usb_mu);
        while (!g_stop && !g_usb_enabled) {
            pthread_cond_wait(&g_usb_cv, &g_usb_mu);
        }
        enabled = g_usb_enabled;
        gen = g_usb_gen;
        if (enabled) {
            uint64_t now = now_ms();
            if (now <= g_usb_enabled_ms || (now - g_usb_enabled_ms) < 3000) fast_out = true;
            for (int k = 0; k < MAX_SLOTS && !fast_out; k++) {
                if ((g_slots[k].connected || g_slots[k].usb_present) && !g_slots[k].host_acked) {
                    fast_out = true;
                }
            }
        }
        pthread_mutex_unlock(&g_usb_mu);

        if (g_stop || !enabled) continue;
        if (gen != seen_gen) {
            close_fd_array(fds);
            seen_gen = gen;
            usleep(ENABLE_SETTLE_MS * 1000);
            continue;
        }

        int i = cur;
        cur = (cur + 1) % MAX_SLOTS;

        if (fds[i] < 0) {
            char p[128];
            snprintf(p, sizeof(p), "%s/ep%d", g_ffs_dir, i * 4 + 2);
            fds[i] = open(p, O_RDONLY | O_CLOEXEC);
            if (fds[i] < 0) {
                usleep(50000);
                continue;
            }
        }

        int slice_ms = fast_out ? OUT_READ_SLICE_MS : OUT_READ_SLICE_IDLE_MS;
        if (has_tmr) arm_timer_ms(tmr, slice_ms);
        ssize_t n = read(fds[i], buf, sizeof(buf));
        int err = errno;
        if (has_tmr) arm_timer_ms(tmr, 0);

        if (n < 0) {
            if (g_stop) break;
            if (err == ENODEV || err == ESHUTDOWN || err == EIO) {
                close(fds[i]);
                fds[i] = -1;
                usleep(50000);
            } else if (err != EINTR && g_verbose) {
                fprintf(stderr, "[slot %d] OUT err %d (%s)\n", i, err, strerror(err));
            }
            continue;
        }
        if (n == 0) continue;

        if (g_verbose) {
            printf("[slot %d] RX OUT (%zd):", i, n);
            for (ssize_t k = 0; k < n && k < 12; k++) printf(" %02x", buf[k]);
            printf("\n");
        }

        if (n >= 4 && buf[0] == 0x08 && buf[2] == 0x0f && buf[3] == 0xc0) {
            pthread_mutex_lock(&g_usb_mu);
            g_slots[i].presence_dirty = true;
            if (g_slots[i].usb_present) g_slots[i].report_dirty = true;
            pthread_cond_broadcast(&g_usb_cv);
            pthread_mutex_unlock(&g_usb_mu);
        } else if (n >= 4 && buf[0] == 0x00 && buf[1] == 0x00 && buf[2] == 0x08 && (buf[3] & 0x40)) {
            uint8_t prev_led;
            pthread_mutex_lock(&g_usb_mu);
            prev_led = g_slots[i].led_cmd;
            g_slots[i].led_cmd = buf[3];
            g_slots[i].host_acked = true;
            g_slots[i].presence_retries_left = 0;
            pthread_mutex_unlock(&g_usb_mu);
            if (prev_led != buf[3]) {
                uint64_t dt = now_ms() - g_start_ms;
                printf(LOG_TS_FMT "[slot %d] RX LED 0x%02x\n",
                       (unsigned long long)(dt / 1000ULL), (unsigned long long)(dt % 1000ULL),
                       i, buf[3]);
            }
            mark_status(true);
        }
    }

    if (has_tmr) timer_delete(tmr);
    close_fd_array(fds);
    return NULL;
}

/* ---------- evdev input handling ---------- */

static bool is_supported_gamepad(int fd, struct input_id *id_out,
                                 char *name_out, size_t name_sz,
                                 char *uniq_out, size_t uniq_sz) {
    struct input_id id;
    if (ioctl(fd, EVIOCGID, &id) < 0) return false;
    if (id.bustype != BUS_BLUETOOTH && id.bustype != BUS_USB) return false;

    unsigned long evbits[(EV_MAX / (sizeof(unsigned long) * 8)) + 1] = {0};
    unsigned long keybits[(KEY_MAX / (sizeof(unsigned long) * 8)) + 1] = {0};
    unsigned long absbits[(ABS_MAX / (sizeof(unsigned long) * 8)) + 1] = {0};
    if (ioctl(fd, EVIOCGBIT(0, sizeof(evbits)), evbits) < 0) return false;
    if (!BIT_TEST(EV_KEY, evbits) || !BIT_TEST(EV_ABS, evbits)) return false;
    if (ioctl(fd, EVIOCGBIT(EV_KEY, sizeof(keybits)), keybits) < 0) return false;
    if (ioctl(fd, EVIOCGBIT(EV_ABS, sizeof(absbits)), absbits) < 0) return false;
    if (!BIT_TEST(BTN_GAMEPAD, keybits) || !BIT_TEST(ABS_X, absbits)) return false;

    *id_out = id;
    char raw_name[128] = {0};
    if (ioctl(fd, EVIOCGNAME(sizeof(raw_name) - 1), raw_name) < 0) {
        snprintf(raw_name, sizeof(raw_name), "Unknown Gamepad");
    }
    sanitize_field(raw_name, name_out, name_sz);
    memset(uniq_out, 0, uniq_sz);
    (void)ioctl(fd, EVIOCGUNIQ(uniq_sz - 1), uniq_out);
    return true;
}

static bool path_already_open(const char *path) {
    for (int i = 0; i < MAX_SLOTS; i++) {
        if (g_slots[i].ev_fd >= 0 && strcmp(g_slots[i].ev_path, path) == 0) return true;
    }
    return false;
}

static bool is_slot_pinned_to_other(int idx, const char *uniq) {
    if (g_pinned_uniq[idx][0] == '\0') return false;
    return strcmp(g_pinned_uniq[idx], uniq) != 0;
}

static int find_slot_for_device(const char *uniq) {
    /* 1. Explicit pin from slots.conf */
    if (uniq[0] != '\0') {
        for (int i = 0; i < MAX_SLOTS; i++) {
            if (g_slots[i].ev_fd < 0 && strcmp(g_pinned_uniq[i], uniq) == 0) {
                return i;
            }
        }
        /* 2. Previous slot held by this controller (if not pinned elsewhere) */
        for (int i = 0; i < MAX_SLOTS; i++) {
            if (g_slots[i].ev_fd < 0 && g_slots[i].has_uniq &&
                strcmp(g_slots[i].uniq, uniq) == 0 && !is_slot_pinned_to_other(i, uniq)) {
                return i;
            }
        }
    }
    /* 3. Unpinned, unused slot */
    for (int i = 0; i < MAX_SLOTS; i++) {
        if (g_slots[i].ev_fd < 0 && !g_slots[i].has_uniq && !is_slot_pinned_to_other(i, uniq)) {
            return i;
        }
    }
    /* 4. Unpinned empty slot */
    for (int i = 0; i < MAX_SLOTS; i++) {
        if (g_slots[i].ev_fd < 0 && !is_slot_pinned_to_other(i, uniq)) return i;
    }
    /* 5. Any empty slot */
    for (int i = 0; i < MAX_SLOTS; i++) {
        if (g_slots[i].ev_fd < 0) return i;
    }
    return -1;
}

static void set_bit(uint8_t *byte, uint8_t mask, bool on) {
    if (on) *byte |= mask;
    else *byte &= (uint8_t)~mask;
}

static bool apply_key(struct pad_state *st, uint16_t code, int32_t val) {
    bool on = (val != 0);
    st->last_key = code;
    st->last_key_val = on ? 1 : 0;
    switch (code) {
        case BTN_SOUTH:      set_bit(&st->btn1, 0x10, on); return true;
        case BTN_EAST:       set_bit(&st->btn1, 0x20, on); return true;
        case BTN_NORTH:      set_bit(&st->btn1, 0x40, on); return true;
        case BTN_WEST:       set_bit(&st->btn1, 0x80, on); return true;
        case BTN_TL:         set_bit(&st->btn1, 0x01, on); return true;
        case BTN_TR:         set_bit(&st->btn1, 0x02, on); return true;
        case KEY_HOMEPAGE:
        case BTN_MODE:       set_bit(&st->btn1, 0x04, on); return true;
        case KEY_BACK:
        case BTN_SELECT:     set_bit(&st->btn0, 0x20, on); return true;
        case BTN_START:      set_bit(&st->btn0, 0x10, on); return true;
        case BTN_THUMBL:     set_bit(&st->btn0, 0x40, on); return true;
        case BTN_THUMBR:     set_bit(&st->btn0, 0x80, on); return true;
        case BTN_DPAD_UP:    set_bit(&st->dpad_key_mask, 0x01, on); return true;
        case BTN_DPAD_DOWN:  set_bit(&st->dpad_key_mask, 0x02, on); return true;
        case BTN_DPAD_LEFT:  set_bit(&st->dpad_key_mask, 0x04, on); return true;
        case BTN_DPAD_RIGHT: set_bit(&st->dpad_key_mask, 0x08, on); return true;
        default: return false;
    }
}

static bool apply_abs(struct slot *s, uint16_t code, int32_t val) {
    if (code >= ABS_CNT) return false;
    switch (code) {
        case ABS_X:
            s->st.raw_lx = scale_stick_raw(val, &s->ax[ABS_X], false);
            s->st.lx = apply_deadzone(s->st.raw_lx);
            return true;
        case ABS_Y:
            s->st.raw_ly = scale_stick_raw(val, &s->ax[ABS_Y], true);
            s->st.ly = apply_deadzone(s->st.raw_ly);
            return true;
        case ABS_RX:
            if (s->has_rx_ry) {
                s->st.raw_rx = scale_stick_raw(val, &s->ax[ABS_RX], false);
                s->st.rx = apply_deadzone(s->st.raw_rx);
                return true;
            }
            return false;
        case ABS_RY:
            if (s->has_rx_ry) {
                s->st.raw_ry = scale_stick_raw(val, &s->ax[ABS_RY], true);
                s->st.ry = apply_deadzone(s->st.raw_ry);
                return true;
            }
            return false;
        case ABS_Z:
            if (s->has_rx_ry) {
                s->st.tl = scale_trigger(val, &s->ax[ABS_Z]);
            } else {
                s->st.raw_rx = scale_stick_raw(val, &s->ax[ABS_Z], false);
                s->st.rx = apply_deadzone(s->st.raw_rx);
            }
            return true;
        case ABS_RZ:
            if (s->has_rx_ry) {
                s->st.tr = scale_trigger(val, &s->ax[ABS_RZ]);
            } else {
                s->st.raw_ry = scale_stick_raw(val, &s->ax[ABS_RZ], true);
                s->st.ry = apply_deadzone(s->st.raw_ry);
            }
            return true;
        case ABS_BRAKE:
            s->st.tl = scale_trigger(val, &s->ax[ABS_BRAKE]);
            return true;
        case ABS_GAS:
            s->st.tr = scale_trigger(val, &s->ax[ABS_GAS]);
            return true;
        case ABS_HAT0X:
            s->st.hat_x = (val < 0) ? -1 : (val > 0 ? 1 : 0);
            return true;
        case ABS_HAT0Y:
            s->st.hat_y = (val < 0) ? -1 : (val > 0 ? 1 : 0);
            return true;
        default:
            return false;
    }
}

static void load_initial_state(struct slot *s, bool is_attach) {
    memset(s->ax, 0, sizeof(s->ax));
    memset(&s->st, 0, sizeof(s->st));

    unsigned long absbits[(ABS_MAX / (sizeof(unsigned long) * 8)) + 1] = {0};
    if (ioctl(s->ev_fd, EVIOCGBIT(EV_ABS, sizeof(absbits)), absbits) == 0) {
        s->has_rx_ry = BIT_TEST(ABS_RX, absbits) && BIT_TEST(ABS_RY, absbits);
        int codes[] = { ABS_X, ABS_Y, ABS_Z, ABS_RX, ABS_RY, ABS_RZ,
                        ABS_BRAKE, ABS_GAS, ABS_HAT0X, ABS_HAT0Y };
        for (size_t i = 0; i < sizeof(codes)/sizeof(codes[0]); i++) {
            int c = codes[i];
            if (BIT_TEST(c, absbits)) {
                struct input_absinfo ai;
                if (ioctl(s->ev_fd, EVIOCGABS(c), &ai) == 0) {
                    s->ax[c].min = ai.minimum;
                    s->ax[c].max = ai.maximum;
                    s->ax[c].present = true;
                    bool is_stick = (c == ABS_X || c == ABS_Y ||
                                     (s->has_rx_ry ? (c == ABS_RX || c == ABS_RY)
                                                   : (c == ABS_Z || c == ABS_RZ)));
                    /* Fresh uhid reports value=0 for 0..65535 sticks before 1st HID packet */
                    if (!(is_attach && is_stick && ai.minimum == 0 && ai.value == 0)) {
                        apply_abs(s, (uint16_t)c, ai.value);
                    }
                }
            }
        }
    }

    unsigned long keystate[(KEY_MAX / (sizeof(unsigned long) * 8)) + 1] = {0};
    if (ioctl(s->ev_fd, EVIOCGKEY(sizeof(keystate)), keystate) >= 0) {
        uint16_t keys[] = { BTN_SOUTH, BTN_EAST, BTN_NORTH, BTN_WEST,
                            BTN_TL, BTN_TR, KEY_HOMEPAGE, BTN_MODE,
                            KEY_BACK, BTN_SELECT, BTN_START, BTN_THUMBL, BTN_THUMBR,
                            BTN_DPAD_UP, BTN_DPAD_DOWN, BTN_DPAD_LEFT, BTN_DPAD_RIGHT };
        for (size_t i = 0; i < sizeof(keys)/sizeof(keys[0]); i++) {
            if (BIT_TEST(keys[i], keystate)) apply_key(&s->st, keys[i], 1);
        }
    }
    s->st.last_key = 0;
    s->st.last_key_val = 0;
}

static void ignored_evict_name(const char *name) {
    for (int i = 0; i < MAX_IGNORED_DEVS; i++) {
        if (g_ignored[i].used && strcmp(g_ignored[i].name, name) == 0) {
            g_ignored[i].used = false;
        }
    }
}

static void ignored_clear_all(void) {
    memset(g_ignored, 0, sizeof(g_ignored));
}

static bool ignored_check_and_mark(const char *name, ino_t ino, dev_t rdev) {
    for (int i = 0; i < MAX_IGNORED_DEVS; i++) {
        if (g_ignored[i].used && g_ignored[i].ino == ino && g_ignored[i].rdev == rdev &&
            strcmp(g_ignored[i].name, name) == 0) {
            g_ignored[i].seen = true;
            return true;
        }
    }
    return false;
}

static void ignored_add(const char *name, ino_t ino, dev_t rdev) {
    int free_idx = -1;
    for (int i = 0; i < MAX_IGNORED_DEVS; i++) {
        if (g_ignored[i].used && strcmp(g_ignored[i].name, name) == 0) {
            free_idx = i;
            break;
        }
        if (!g_ignored[i].used && free_idx < 0) free_idx = i;
    }
    if (free_idx < 0) return;
    snprintf(g_ignored[free_idx].name, sizeof(g_ignored[free_idx].name), "%s", name);
    g_ignored[free_idx].ino = ino;
    g_ignored[free_idx].rdev = rdev;
    g_ignored[free_idx].seen = true;
    g_ignored[free_idx].used = true;
}

static bool scan_input_devices(void) {
    uint64_t t0_us = now_us();
    bool need_retry = false;
    DIR *dir = opendir("/dev/input");
    if (!dir) return false;

    for (int i = 0; i < MAX_IGNORED_DEVS; i++) g_ignored[i].seen = false;

    struct dirent *de;
    while ((de = readdir(dir)) != NULL) {
        if (strncmp(de->d_name, "event", 5) != 0) continue;
        char path[64];
        snprintf(path, sizeof(path), "/dev/input/%s", de->d_name);
        if (path_already_open(path)) continue;

        /* Skip already-probed non-gamepad nodes via stat() to avoid close() RCU stalls (29-110ms on event0) */
        struct stat st;
        if (stat(path, &st) != 0) {
            need_retry = true;
            continue;
        }
        if (ignored_check_and_mark(de->d_name, st.st_ino, st.st_rdev)) continue;

        int fd = open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
        if (fd < 0) {
            if (errno == EACCES || errno == ENOENT || errno == EAGAIN) need_retry = true;
            continue;
        }

        struct input_id id;
        char name[128], uniq[64];
        if (!is_supported_gamepad(fd, &id, name, sizeof(name), uniq, sizeof(uniq))) {
            close(fd);
            ignored_add(de->d_name, st.st_ino, st.st_rdev);
            continue;
        }
        int idx = find_slot_for_device(uniq);
        if (idx < 0) {
            close(fd);
            continue;
        }
        if (g_grab) {
            if (ioctl(fd, EVIOCGRAB, 1) < 0 && g_verbose) {
                fprintf(stderr, "[slot %d] EVIOCGRAB %s failed: %s\n", idx, path, strerror(errno));
            }
        }

        struct slot *s = &g_slots[idx];
        s->ev_fd = fd;
        s->ev_mono_clock = false;
        s->last_mid_ev_ms = 0;
        s->has_prev_raw = false;
#ifdef EVIOCSCLOCKID
        {
            int clkid = CLOCK_MONOTONIC;
            if (ioctl(fd, EVIOCSCLOCKID, &clkid) == 0) s->ev_mono_clock = true;
        }
#endif
        snprintf(s->ev_path, sizeof(s->ev_path), "%s", path);
        snprintf(s->dev_name, sizeof(s->dev_name), "%s", name);
        snprintf(s->vidpid, sizeof(s->vidpid), "%04x:%04x", id.vendor, id.product);
        if (uniq[0] != '\0') {
            snprintf(s->uniq, sizeof(s->uniq), "%s", uniq);
            if (id.bustype == BUS_BLUETOOTH) {
                format_bt_mac(uniq, s->mac_disp, sizeof(s->mac_disp));
            } else {
                snprintf(s->mac_disp, sizeof(s->mac_disp), "%s", uniq);
            }
            s->has_uniq = true;
        } else {
            s->uniq[0] = '\0';
            s->mac_disp[0] = '\0';
            s->has_uniq = false;
        }
        load_initial_state(s, true);
        uint64_t dt = now_ms() - g_start_ms;
        printf(LOG_TS_FMT "[slot %d] ATTACH %s %s name=\"%s\" mac=\"%s\" rx_ry=%d mono=%d\n",
               (unsigned long long)(dt / 1000ULL), (unsigned long long)(dt % 1000ULL),
               idx, path, s->vidpid, name, s->mac_disp, s->has_rx_ry, s->ev_mono_clock ? 1 : 0);
        slot_set_connected(s, true, false);
    }
    closedir(dir);

    for (int i = 0; i < MAX_IGNORED_DEVS; i++) {
        if (g_ignored[i].used && !g_ignored[i].seen) g_ignored[i].used = false;
    }

    uint64_t dt_us = now_us() - t0_us;
    g_scan_cnt++;
    if (dt_us > g_scan_max_us) g_scan_max_us = dt_us;
    return need_retry;
}

static void detach_slot(struct slot *s, bool immediate) {
    if (s->ev_fd < 0) return;
    uint64_t dt = now_ms() - g_start_ms;
    printf(LOG_TS_FMT "[slot %d] DETACH %s mac=\"%s\"%s\n",
           (unsigned long long)(dt / 1000ULL), (unsigned long long)(dt % 1000ULL),
           s->id, s->ev_path, s->mac_disp, immediate ? " (immediate)" : " (grace 25s)");
    close(s->ev_fd);
    s->ev_fd = -1;
    s->ev_mono_clock = false;
    s->last_mid_ev_ms = 0;
    s->has_prev_raw = false;
    s->ev_path[0] = '\0';
    memset(&s->st, 0, sizeof(s->st));
    slot_set_connected(s, false, immediate);
}

static void handle_reload(void) {
    printf("[x360w_bridge] RELOAD\n");
    int old_dz = g_deadzone;
    load_config_file();
    if (g_deadzone != old_dz) {
        printf("[x360w_bridge] deadzone %d -> %d\n", old_dz, g_deadzone);
        for (int i = 0; i < MAX_SLOTS; i++) {
            if (g_slots[i].ev_fd >= 0) {
                g_slots[i].st.lx = apply_deadzone(g_slots[i].st.raw_lx);
                g_slots[i].st.ly = apply_deadzone(g_slots[i].st.raw_ly);
                g_slots[i].st.rx = apply_deadzone(g_slots[i].st.raw_rx);
                g_slots[i].st.ry = apply_deadzone(g_slots[i].st.raw_ry);
                slot_push_report(&g_slots[i], true);
            }
        }
    }

    char prev_pins[MAX_SLOTS][64];
    memcpy(prev_pins, g_pinned_uniq, sizeof(prev_pins));
    load_slots_conf();
    if (memcmp(prev_pins, g_pinned_uniq, sizeof(prev_pins)) != 0) {
        bool need_rescan = false;
        for (int i = 0; i < MAX_SLOTS; i++) {
            if (g_slots[i].ev_fd >= 0 && g_slots[i].has_uniq) {
                for (int j = 0; j < MAX_SLOTS; j++) {
                    if (j != i && strcmp(g_pinned_uniq[j], g_slots[i].uniq) == 0) {
                        need_rescan = true;
                    }
                }
            }
        }
        if (need_rescan) {
            for (int i = 0; i < MAX_SLOTS; i++) {
                detach_slot(&g_slots[i], true);
                g_slots[i].has_uniq = false;
                g_slots[i].uniq[0] = '\0';
                g_slots[i].mac_disp[0] = '\0';
            }
            /* Brief pause so host processes 08 00 disconnect before re-attach */
            usleep(120000);
            scan_input_devices();
        }
    }

    if (access(PING_PATH, F_OK) == 0) {
        unlink(PING_PATH);
        uint64_t now = now_ms();
        pthread_mutex_lock(&g_usb_mu);
        for (int i = 0; i < MAX_SLOTS; i++) {
            if (g_slots[i].connected) {
                g_slots[i].usb_present = true;
                g_slots[i].detach_at = 0;
                g_slots[i].host_acked = false;
                g_slots[i].presence_dirty = true;
                g_slots[i].presence_retries_left = PRESENCE_MAX_RETRIES;
                g_slots[i].presence_retry_at = now + PRESENCE_RETRY_FIRST_MS;
                g_slots[i].report_dirty = true;
                g_slots[i].btn_dirty = true;
            } else {
                g_slots[i].usb_present = false;
                g_slots[i].detach_at = 0;
                g_slots[i].host_acked = false;
                g_slots[i].led_cmd = 0;
                g_slots[i].presence_retries_left = 0;
                g_slots[i].presence_dirty = true;
                g_slots[i].report_dirty = false;
                g_slots[i].btn_dirty = false;
            }
            g_slots[i].has_sent = false;
            g_slots[i].dirty_since = 0;
            g_slots[i].next_tx_at = 0;
            g_slots[i].next_btn_at = 0;
            g_slots[i].next_analog_at = 0;
        }
        pthread_cond_broadcast(&g_usb_cv);
        pthread_mutex_unlock(&g_usb_mu);
        printf("[x360w_bridge] PING sent to all slots\n");
    }
    mark_status(true);
}

static void drain_evdev(struct slot *s) {
    struct input_event evs[64];
    bool dirty = false;
    bool urgent = false;
    for (;;) {
        ssize_t n = read(s->ev_fd, evs, sizeof(evs));
        if (n < 0) {
            if (errno == EAGAIN || errno == EWOULDBLOCK) break;
            detach_slot(s, false);
            return;
        }
        if (n == 0) {
            detach_slot(s, false);
            return;
        }
        int cnt = (int)(n / (ssize_t)sizeof(evs[0]));
        int syns = 0;
        for (int i = 0; i < cnt; i++) {
            if (evs[i].type == EV_KEY) {
                if (apply_key(&s->st, evs[i].code, evs[i].value)) dirty = true;
                urgent = true;
                touch_activity();
                mark_status(true); /* Even unmapped keys update last_key in status */
                if (g_verbose) {
                    printf("[slot %d] KEY code=%u (0x%x) val=%d\n",
                           s->id, evs[i].code, evs[i].code, evs[i].value);
                }
            } else if (evs[i].type == EV_ABS) {
                if (apply_abs(s, evs[i].code, evs[i].value)) dirty = true;
            } else if (evs[i].type == EV_SYN && evs[i].code == SYN_DROPPED) {
                uint64_t dt = now_ms() - g_start_ms;
                fprintf(stderr, "[+%llu.%03llus][slot %d] SYN_DROPPED -> resync\n",
                        (unsigned long long)(dt / 1000ULL), (unsigned long long)(dt % 1000ULL),
                        s->id);
                load_initial_state(s, false);
                slot_push_report(s, true);
                dirty = false;
                urgent = false;
            } else if (evs[i].type == EV_SYN && evs[i].code == SYN_REPORT) {
                s->ev_cnt++;
                syns++;
                uint64_t cur_ms = now_ms();
                uint64_t ev_ms = cur_ms;
                if (s->ev_mono_clock) {
                    ev_ms = (uint64_t)evs[i].time.tv_sec * 1000ULL +
                            (uint64_t)(evs[i].time.tv_usec / 1000L);
                    if (cur_ms > ev_ms) {
                        uint64_t age = cur_ms - ev_ms;
                        if (age > s->ev_age_max_ms) s->ev_age_max_ms = age;
                        if (age >= 20) s->ev_age_gt20++;
                    }
                }
                int16_t rlx = s->st.raw_lx, rly = s->st.raw_ly;
                int16_t rrx = s->st.raw_rx, rry = s->st.raw_ry;
                int max_d = 0;
                if (s->has_prev_raw) {
                    int d0 = abs((int)rlx - (int)s->prev_raw_lx);
                    int d1 = abs((int)rly - (int)s->prev_raw_ly);
                    int d2 = abs((int)rrx - (int)s->prev_raw_rx);
                    int d3 = abs((int)rry - (int)s->prev_raw_ry);
                    max_d = d0;
                    if (d1 > max_d) max_d = d1;
                    if (d2 > max_d) max_d = d2;
                    if (d3 > max_d) max_d = d3;
                }
                s->prev_raw_lx = rlx; s->prev_raw_ly = rly;
                s->prev_raw_rx = rrx; s->prev_raw_ry = rry;
                s->has_prev_raw = true;
                if (max_d >= 512) {
                    s->stick_ev++;
                    if (s->last_mid_ev_ms > 0 && ev_ms > s->last_mid_ev_ms) {
                        uint64_t gap = ev_ms - s->last_mid_ev_ms;
                        if (gap < 500) {
                            int bi = (gap < 12) ? 0 : (gap < 25) ? 1 : (gap < 50) ? 2 :
                                     (gap < 100) ? 3 : 4;
                            s->stick_dt_hist[bi]++;
                        }
                        if (gap >= 60 && gap <= 500 && max_d >= 1024) {
                            s->bt_gap_gt60++;
                            if (gap > s->bt_gap_max_ms) s->bt_gap_max_ms = gap;
                            if (g_verbose || s->bt_gap_logs < 15) {
                                s->bt_gap_logs++;
                                uint64_t dt = cur_ms - g_start_ms;
                                printf(LOG_TS_FMT "[slot %d] BT_GAP %llums d=%d\n",
                                       (unsigned long long)(dt / 1000ULL),
                                       (unsigned long long)(dt % 1000ULL),
                                       s->id, (unsigned long long)gap, max_d);
                            }
                        }
                    }
                    s->last_mid_ev_ms = ev_ms;
                }
                if (dirty) {
                    slot_push_report(s, urgent);
                    dirty = false;
                    urgent = false;
                }
            }
        }
        if (syns >= 4) s->bt_burst++;
    }
    if (dirty) slot_push_report(s, urgent);
}

/* ---------- ep0 control event handling (dedicated thread) ---------- */
/*
 * Linux 3.4 FunctionFS ep0 has no .poll() handler, so poll() returns POLLIN
 * unconditionally (DEFAULT_POLLMASK) and a blocking read(ep0) in the main loop
 * freezes evdev polling and hot-plug scanning until the next USB event.
 */

static void *usb_ep0_thread(void *arg) {
    int ep0 = *(int *)arg;
    (void)setpriority(PRIO_PROCESS, 0, -5);
    timer_t tmr = 0;
    bool has_tmr = (create_thread_timer(&tmr, SIGUSR1) == 0);

    while (!g_stop) {
        struct usb_functionfs_event ev;
        if (has_tmr) arm_timer_ms(tmr, EP0_READ_SLICE_MS);
        ssize_t n = read(ep0, &ev, sizeof(ev));
        int err = errno;
        if (has_tmr) arm_timer_ms(tmr, 0);

        if (n < 0) {
            if (g_stop) break;
            if (err == EINTR || err == EAGAIN) continue;
            if (g_verbose) fprintf(stderr, "[usb] ep0 read err %d (%s)\n", err, strerror(err));
            usleep(50000);
            continue;
        }
        if (n != (ssize_t)sizeof(ev)) continue;

        switch (ev.type) {
            case FUNCTIONFS_BIND:
                printf(LOG_TS_FMT "[usb] BIND\n",
                       (unsigned long long)((now_ms() - g_start_ms) / 1000ULL),
                       (unsigned long long)((now_ms() - g_start_ms) % 1000ULL));
                break;
            case FUNCTIONFS_UNBIND:
                printf(LOG_TS_FMT "[usb] UNBIND\n",
                       (unsigned long long)((now_ms() - g_start_ms) / 1000ULL),
                       (unsigned long long)((now_ms() - g_start_ms) % 1000ULL));
                usb_set_enabled(false);
                break;
            case FUNCTIONFS_ENABLE:
                printf(LOG_TS_FMT "[usb] ENABLE\n",
                       (unsigned long long)((now_ms() - g_start_ms) / 1000ULL),
                       (unsigned long long)((now_ms() - g_start_ms) % 1000ULL));
                usb_set_enabled(true);
                break;
            case FUNCTIONFS_DISABLE:
                printf(LOG_TS_FMT "[usb] DISABLE\n",
                       (unsigned long long)((now_ms() - g_start_ms) / 1000ULL),
                       (unsigned long long)((now_ms() - g_start_ms) % 1000ULL));
                usb_set_enabled(false);
                break;
            case FUNCTIONFS_SUSPEND:
                if (g_verbose) printf("[usb] SUSPEND\n");
                break;
            case FUNCTIONFS_RESUME:
                if (g_verbose) printf("[usb] RESUME\n");
                break;
            case FUNCTIONFS_SETUP: {
                struct usb_ctrlrequest *cr = &ev.u.setup;
                if (g_verbose) {
                    printf("[usb] SETUP rt=0x%02x r=0x%02x v=0x%04x idx=0x%04x len=%u\n",
                           cr->bRequestType, cr->bRequest, le16toh(cr->wValue),
                           le16toh(cr->wIndex), le16toh(cr->wLength));
                }
                char dummy = 0;
                if (cr->bRequestType & USB_DIR_IN) (void)read(ep0, &dummy, 0);
                else (void)write(ep0, &dummy, 0);
                break;
            }
            default:
                break;
        }
    }

    if (has_tmr) timer_delete(tmr);
    return NULL;
}

/* ---------- main ---------- */

static void usage(const char *argv0) {
    fprintf(stderr,
            "Usage: %s [--ffs-dir /dev/usb-ffs/adb] [--deadzone N] [--no-grab] [--verbose]\n",
            argv0);
}

int main(int argc, char **argv) {
    load_config_file();
    load_slots_conf();

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--ffs-dir") == 0 && i + 1 < argc) {
            g_ffs_dir = argv[++i];
        } else if (strcmp(argv[i], "--deadzone") == 0 && i + 1 < argc) {
            g_deadzone = atoi(argv[++i]);
        } else if (strcmp(argv[i], "--no-grab") == 0) {
            g_grab = false;
        } else if (strcmp(argv[i], "--verbose") == 0 || strcmp(argv[i], "-v") == 0) {
            g_verbose = true;
        } else {
            usage(argv[0]);
            return 1;
        }
    }

    setvbuf(stdout, NULL, _IOLBF, 0);
    setvbuf(stderr, NULL, _IOLBF, 0);

    struct sigaction sa_term = {0};
    sa_term.sa_handler = on_term;
    sigaction(SIGTERM, &sa_term, NULL);
    sigaction(SIGINT, &sa_term, NULL);

    struct sigaction sa_hup = {0};
    sa_hup.sa_handler = on_hup;
    sigaction(SIGHUP, &sa_hup, NULL);

    struct sigaction sa_wake = {0};
    sa_wake.sa_handler = on_wake;
    sigaction(SIGUSR1, &sa_wake, NULL);
    sigaction(SIGUSR2, &sa_wake, NULL);
    signal(SIGPIPE, SIG_IGN);

    pthread_condattr_t cattr;
    pthread_condattr_init(&cattr);
    pthread_condattr_setclock(&cattr, CLOCK_MONOTONIC);
    pthread_cond_init(&g_usb_cv, &cattr);
    pthread_condattr_destroy(&cattr);

    for (int i = 0; i < MAX_SLOTS; i++) {
        memset(&g_slots[i], 0, sizeof(g_slots[i]));
        g_slots[i].id = i;
        g_slots[i].ev_fd = -1;
    }

    char ep0_path[128];
    snprintf(ep0_path, sizeof(ep0_path), "%s/ep0", g_ffs_dir);
    int ep0 = open(ep0_path, O_RDWR | O_CLOEXEC);
    if (ep0 < 0) {
        fprintf(stderr, "open %s failed: %s\n", ep0_path, strerror(errno));
        return 1;
    }

    if (ffs_write_descriptors(ep0) < 0) {
        close(ep0);
        return 2;
    }

    wakelock_set(true);
    (void)setpriority(PRIO_PROCESS, 0, -15);
    init_status_storage();

    g_start_ms = now_ms();
    g_last_activity_ms = g_start_ms;
    pthread_t ep0_thr, in_thr, out_thr;
    pthread_create(&ep0_thr, NULL, usb_ep0_thread, &ep0);
    pthread_create(&in_thr, NULL, usb_in_thread, NULL);
    pthread_create(&out_thr, NULL, usb_out_thread, NULL);

    int inot_fd = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
    bool has_inot = false;
    if (inot_fd >= 0) {
        if (inotify_add_watch(inot_fd, "/dev/input",
                              IN_CREATE | IN_ATTRIB | IN_MOVED_TO | IN_DELETE) >= 0) {
            has_inot = true;
        } else {
            close(inot_fd);
            inot_fd = -1;
        }
    }

    printf("[x360w_bridge] READY on %s (grab=%d deadzone=%d verbose=%d inotify=%d status=%s)\n",
           g_ffs_dir, g_grab, g_deadzone, g_verbose,
           has_inot ? 1 : 0, g_status_is_tmpfs ? "tmpfs" : "disk");

    bool scan_retry = scan_input_devices();
    /* Exclude initial startup scan (which probes event0..N once) from runtime scan_max */
    uint64_t init_scan_us = g_scan_max_us;
    g_scan_max_us = 0;
    flush_status_if_due(true);
    if (g_status_is_tmpfs) {
        unlink(STATUS_PATH);
        if (symlink(g_status_path, STATUS_PATH) < 0) {
            fprintf(stderr, "[x360w_bridge] symlink %s -> %s failed: %s (falling back)\n",
                    STATUS_PATH, g_status_path, strerror(errno));
            g_status_is_tmpfs = false;
            g_status_path = STATUS_PATH;
            g_status_tmp = STATUS_TMP_PATH;
            flush_status_if_due(true);
        }
    }

    struct stat dir_st;
    time_t last_dir_mtime = 0, last_dir_ctime = 0;
    if (stat("/dev/input", &dir_st) == 0) {
        last_dir_mtime = dir_st.st_mtime;
        last_dir_ctime = dir_st.st_ctime;
    }
    bool scan_pending = false;
    uint64_t next_scan = now_ms() + (scan_retry ? SCAN_RETRY_MS
                                                : (has_inot ? SCAN_FALLBACK_MS : SCAN_INTERVAL_MS));

    while (!g_stop) {
        struct pollfd pfds[MAX_SLOTS + 1];
        int map[MAX_SLOTS + 1];
        int nfds = 0;

        for (int i = 0; i < MAX_SLOTS; i++) {
            if (g_slots[i].ev_fd >= 0) {
                pfds[nfds].fd = g_slots[i].ev_fd;
                pfds[nfds].events = POLLIN;
                map[nfds++] = i;
            }
        }
        if (has_inot) {
            pfds[nfds].fd = inot_fd;
            pfds[nfds].events = POLLIN;
            map[nfds++] = -1;
        }

        uint64_t t = now_ms();
        int timeout = (next_scan > t) ? (int)(next_scan - t) : 10;
        if (g_status_dirty && timeout > STATUS_MIN_INTERVAL_MS) {
            timeout = STATUS_MIN_INTERVAL_MS;
        }
        if (timeout > 1000) timeout = 1000;
        int pr = poll(nfds > 0 ? pfds : NULL, (nfds_t)nfds, timeout);
        if (pr < 0) {
            if (errno == EINTR) {
                if (g_reload) {
                    g_reload = 0;
                    handle_reload();
                    flush_status_if_due(true);
                }
                continue;
            }
            fprintf(stderr, "poll error: %s\n", strerror(errno));
            break;
        }

        uint64_t loop_t0 = now_ms();
        if (pr > 0) {
            for (int i = 0; i < nfds; i++) {
                if (!pfds[i].revents) continue;
                if (map[i] < 0) {
                    char ibuf[1024] __attribute__((aligned(__alignof__(struct inotify_event))));
                    for (;;) {
                        ssize_t nr = read(inot_fd, ibuf, sizeof(ibuf));
                        if (nr <= 0) break;
                        for (ssize_t off = 0; off < nr; ) {
                            struct inotify_event *ie = (struct inotify_event *)(ibuf + off);
                            if (ie->mask & IN_Q_OVERFLOW) {
                                ignored_clear_all();
                                scan_pending = true;
                            } else if (ie->len > 0 && strncmp(ie->name, "event", 5) == 0) {
                                if (ie->mask & (IN_DELETE | IN_CREATE | IN_MOVED_TO)) {
                                    ignored_evict_name(ie->name);
                                }
                                if (ie->mask & (IN_CREATE | IN_ATTRIB | IN_MOVED_TO)) {
                                    scan_pending = true;
                                }
                            }
                            off += (ssize_t)(sizeof(struct inotify_event) + ie->len);
                        }
                    }
                    continue;
                }
                struct slot *s = &g_slots[map[i]];
                if (pfds[i].revents & (POLLHUP | POLLERR | POLLNVAL)) {
                    detach_slot(s, false);
                } else if (pfds[i].revents & POLLIN) {
                    drain_evdev(s);
                }
            }
        }

        bool did_reload = false;
        if (g_reload) {
            g_reload = 0;
            did_reload = true;
            handle_reload();
        }

        uint64_t t_after = now_ms();
        if (!scan_pending && t_after >= next_scan) {
            if (scan_retry || !has_inot) {
                scan_pending = true;
            } else if (stat("/dev/input", &dir_st) == 0 &&
                       (dir_st.st_mtime != last_dir_mtime || dir_st.st_ctime != last_dir_ctime)) {
                last_dir_mtime = dir_st.st_mtime;
                last_dir_ctime = dir_st.st_ctime;
                scan_pending = true;
            } else {
                next_scan = t_after + SCAN_FALLBACK_MS;
            }
        }
        if (scan_pending) {
            scan_pending = false;
            scan_retry = scan_input_devices();
            if (stat("/dev/input", &dir_st) == 0) {
                last_dir_mtime = dir_st.st_mtime;
                last_dir_ctime = dir_st.st_ctime;
            }
            next_scan = now_ms() + (scan_retry ? SCAN_RETRY_MS
                                               : (has_inot ? SCAN_FALLBACK_MS : SCAN_INTERVAL_MS));
        }

        flush_status_if_due(false);
        if (!did_reload) {
            uint64_t loop_ms = now_ms() - loop_t0;
            if (loop_ms > g_main_max_ms) g_main_max_ms = loop_ms;
            if (loop_ms >= 25 && (g_verbose || g_main_stall_logs < 20)) {
                g_main_stall_logs++;
                uint64_t dt = now_ms() - g_start_ms;
                fprintf(stderr, "[+%llu.%03llus][warn] main stall %llums\n",
                        (unsigned long long)(dt / 1000ULL), (unsigned long long)(dt % 1000ULL),
                        (unsigned long long)loop_ms);
            }
        }
    }

    printf("[x360w_bridge] SHUTDOWN\n");
    g_stop = 1;
    if (inot_fd >= 0) close(inot_fd);
    for (int i = 0; i < MAX_SLOTS; i++) detach_slot(&g_slots[i], true);
    usb_set_enabled(false);
    unlink(STATUS_PATH);
    unlink(STATUS_TMP_PATH);
    if (g_status_is_tmpfs) {
        unlink(STATUS_TMPFS_PATH);
        unlink(STATUS_TMPFS_TMP);
    }
    pthread_kill(ep0_thr, SIGUSR1);
    pthread_kill(in_thr, SIGUSR1);
    pthread_kill(out_thr, SIGUSR2);
    pthread_join(ep0_thr, NULL);
    pthread_join(in_thr, NULL);
    pthread_join(out_thr, NULL);
    printf("[x360w_bridge] loop main_max=%llums init_scan=%llums scan_n=%llu scan_max=%lluus stat_max=%lluus\n",
           (unsigned long long)g_main_max_ms,
           (unsigned long long)(init_scan_us / 1000ULL),
           (unsigned long long)g_scan_cnt,
           (unsigned long long)g_scan_max_us,
           (unsigned long long)g_stat_max_us);
    for (int i = 0; i < MAX_SLOTS; i++) {
        if (g_slots[i].ev_cnt || g_slots[i].tx_ok || g_slots[i].tx_eintr || g_slots[i].tx_err) {
            uint64_t avg = g_slots[i].tx_ok ? (g_slots[i].tx_sum_ms / g_slots[i].tx_ok) : 0;
            printf("[slot %d] stats ev=%llu sev=%llu drop=%llu burst=%llu ev_max=%llums ev_gt20=%llu gap60=%llu gap_max=%llums dt_h=%llu/%llu/%llu/%llu/%llu tx_ok=%llu btn=%llu q_max=%llums bq_max=%llums avg=%llums max=%llums gt20=%llu eintr=%llu err=%llu\n",
                   i, (unsigned long long)g_slots[i].ev_cnt,
                   (unsigned long long)g_slots[i].stick_ev,
                   (unsigned long long)g_slots[i].drop_jitter,
                   (unsigned long long)g_slots[i].bt_burst,
                   (unsigned long long)g_slots[i].ev_age_max_ms,
                   (unsigned long long)g_slots[i].ev_age_gt20,
                   (unsigned long long)g_slots[i].bt_gap_gt60,
                   (unsigned long long)g_slots[i].bt_gap_max_ms,
                   (unsigned long long)g_slots[i].stick_dt_hist[0],
                   (unsigned long long)g_slots[i].stick_dt_hist[1],
                   (unsigned long long)g_slots[i].stick_dt_hist[2],
                   (unsigned long long)g_slots[i].stick_dt_hist[3],
                   (unsigned long long)g_slots[i].stick_dt_hist[4],
                   (unsigned long long)g_slots[i].tx_ok,
                   (unsigned long long)g_slots[i].tx_btn,
                   (unsigned long long)g_slots[i].q_max_ms,
                   (unsigned long long)g_slots[i].btn_q_max_ms,
                   (unsigned long long)avg,
                   (unsigned long long)g_slots[i].tx_max_ms,
                   (unsigned long long)g_slots[i].tx_gt20,
                   (unsigned long long)g_slots[i].tx_eintr,
                   (unsigned long long)g_slots[i].tx_err);
        }
    }
    close(ep0);
    wakelock_set(false);
    return 0;
}
