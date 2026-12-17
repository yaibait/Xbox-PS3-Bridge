package dev.binh.xboxps3bridge;

import android.content.Context;
import android.content.res.AssetManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class BridgeRepo {
    private static final String DEVICE_DIR = "/data/local/x360w";
    private static final String PID_FILE = "/data/local/tmp/x360w_bridge.pid";
    private static final String STATUS_FILE = "/data/local/tmp/x360w_status.txt";
    private static final String LOG_FILE = "/data/local/tmp/x360w_bridge.log";
    private static final String PING_FILE = "/data/local/tmp/x360w_ping";
    private static final String AUTOSTART_HOOK = "/data/adb/service.d/98-x360w-autostart.sh";
    private static final String FALLBACK_HOME_FILE = DEVICE_DIR + "/fallback-home.conf";
    public static final String DEFAULT_FALLBACK_HOME =
            "org.lineageos.trebuchet/com.android.launcher3.searchlauncher.SearchLauncher";
    private static final String[] ASSETS = new String[] {
        "x360w_bridge", "x360w-mode.sh", "adb-mode.sh", "idle-watchdog.sh", "98-x360w-autostart.sh"
    };
    private static final String IDLE_FILE = "/data/local/tmp/x360w_idle.txt";
    private static final String WD_PID_FILE = "/data/local/tmp/x360w_watchdog.pid";

    private final SuShell shell;

    public BridgeRepo(SuShell shell) {
        this.shell = shell;
    }

    public boolean connectRoot(boolean forceRetry) {
        return shell.connect(forceRetry);
    }

    public boolean installFromAssets(Context ctx, boolean force) {
        if (!shell.connect(false)) return false;
        if (!force) {
            SuShell.Result chk = shell.exec("[ -x " + DEVICE_DIR + "/x360w_bridge ] && [ -x "
                    + DEVICE_DIR + "/x360w-mode.sh ] && [ -x " + DEVICE_DIR + "/adb-mode.sh ] && echo OK");
            if (chk.ok && chk.output.trim().equals("OK")) return true;
        }
        try {
            AssetManager am = ctx.getAssets();
            File cache = new File(ctx.getCacheDir(), "x360w_pkg");
            if (!cache.exists()) cache.mkdirs();
            byte[] buf = new byte[8192];
            for (String name : ASSETS) {
                File out = new File(cache, name);
                try (InputStream is = am.open(name); FileOutputStream fos = new FileOutputStream(out)) {
                    int n;
                    while ((n = is.read(buf)) > 0) fos.write(buf, 0, n);
                }
            }
            String cp = "mkdir -p " + DEVICE_DIR
                    + " && cp -f " + cache.getAbsolutePath() + "/* " + DEVICE_DIR + "/"
                    + " && chmod 0755 " + DEVICE_DIR + "/*"
                    + " && chown root:root " + DEVICE_DIR + "/*"
                    + " && cp -f " + DEVICE_DIR + "/98-x360w-autostart.sh " + AUTOSTART_HOOK
                    + " && chmod 0755 " + AUTOSTART_HOOK;
            return shell.exec(cp).ok;
        } catch (Throwable t) {
            return false;
        }
    }

    public Models.BridgeSnapshot pollSnapshot() {
        Models.BridgeSnapshot snap = new Models.BridgeSnapshot();
        if (!shell.connect(false)) {
            snap.hasRoot = false;
            return snap;
        }
        snap.hasRoot = true;

        String cmd = "U=/sys/class/android_usb/android0; "
                + "echo USB=$(cat $U/idVendor 2>/dev/null):$(cat $U/idProduct 2>/dev/null):$(cat $U/state 2>/dev/null); "
                + "P=$(cat " + PID_FILE + " 2>/dev/null); "
                + "if [ -n \"$P\" ] && kill -0 \"$P\" 2>/dev/null; then A=1; else A=0; fi; "
                + "echo ALIVE=$A; "
                + "echo BIN=$([ -x " + DEVICE_DIR + "/x360w_bridge ] && echo 1 || echo 0); "
                + "echo AUTO=$([ -f " + DEVICE_DIR + "/autostart ] && echo 1 || echo 0); "
                + "echo BT=$(settings get global bluetooth_on 2>/dev/null); "
                + "WP=$(cat " + WD_PID_FILE + " 2>/dev/null); "
                + "echo WD=$([ -n \"$WP\" ] && kill -0 \"$WP\" 2>/dev/null && echo 1 || echo 0); "
                + "echo HOME=$(cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME 2>/dev/null | tail -n 1); "
                + "echo '---CFG---'; cat " + DEVICE_DIR + "/config.conf 2>/dev/null; "
                + "echo '---SLOTS---'; cat " + DEVICE_DIR + "/slots.conf 2>/dev/null; "
                + "echo '---IDLE---'; cat " + IDLE_FILE + " 2>/dev/null; "
                + "if [ \"$A\" = \"1\" ]; then "
                + "echo '---STATUS---'; cat " + STATUS_FILE + " 2>/dev/null; "
                + "else "
                + "echo '---INPUT---'; cat /proc/bus/input/devices 2>/dev/null; "
                + "fi";

        SuShell.Result r = shell.exec(cmd);
        if (!r.ok && "ROOT_DENIED".equals(r.output)) {
            snap.hasRoot = false;
            return snap;
        }

        String section = "";
        List<String> inputLines = new ArrayList<>();
        String[] lines = r.output.split("\n");
        for (String line : lines) {
            if (line.equals("---CFG---") || line.equals("---SLOTS---") || line.equals("---IDLE---")
                    || line.equals("---STATUS---") || line.equals("---INPUT---")) {
                section = line;
                continue;
            }
            if (section.isEmpty()) {
                if (line.startsWith("USB=")) {
                    String[] p = line.substring(4).split(":", -1);
                    if (p.length >= 1) snap.usbVid = p[0].trim();
                    if (p.length >= 2) snap.usbPid = p[1].trim();
                    if (p.length >= 3) snap.usbState = p[2].trim();
                } else if (line.startsWith("ALIVE=")) {
                    snap.daemonAlive = line.endsWith("1");
                } else if (line.startsWith("BIN=")) {
                    snap.binaryInstalled = line.endsWith("1");
                } else if (line.startsWith("AUTO=")) {
                    snap.autoStart = line.endsWith("1");
                } else if (line.startsWith("BT=")) {
                    snap.btEnabled = line.trim().equals("BT=1");
                } else if (line.startsWith("WD=")) {
                    snap.watchdogAlive = line.trim().equals("WD=1");
                } else if (line.startsWith("HOME=")) {
                    snap.isDefaultHome = line.contains("dev.binh.xboxps3bridge");
                }
            } else if (section.equals("---CFG---")) {
                if (line.startsWith("DEADZONE=") || line.startsWith("deadzone=")) {
                    snap.deadzone = parseInt(line.substring(9), 2500);
                } else if (line.startsWith("GRAB=") || line.startsWith("grab=")) {
                    snap.grab = !line.endsWith("0");
                } else if (line.startsWith("VERBOSE=") || line.startsWith("verbose=")) {
                    snap.verbose = line.endsWith("1");
                } else if (line.startsWith("AUTO_SHUTDOWN_MIN=")) {
                    snap.autoShutdownMin = parseInt(line.substring(18), 10);
                }
            } else if (section.equals("---IDLE---")) {
                if (line.startsWith("state=")) {
                    snap.idleState = line.substring(6).trim();
                } else if (line.startsWith("remaining=")) {
                    snap.idleRemaining = parseInt(line.substring(10), -1);
                }
            } else if (section.equals("---SLOTS---")) {
                if (line.length() >= 2 && line.charAt(1) == '='
                        && line.charAt(0) >= '0' && line.charAt(0) < '4') {
                    snap.pinnedUniq[line.charAt(0) - '0'] = line.substring(2).trim();
                }
            } else if (section.equals("---STATUS---")) {
                if (line.startsWith("usb=")) {
                    snap.usbEnabled = line.endsWith("1");
                } else if (line.startsWith("deadzone=")) {
                    snap.deadzone = parseInt(line.substring(9), snap.deadzone);
                } else if (line.startsWith("grab=")) {
                    snap.grab = line.endsWith("1");
                } else if (line.startsWith("verbose=")) {
                    snap.verbose = line.endsWith("1");
                } else if (line.startsWith("slot=")) {
                    parseStatusSlot(line.substring(5), snap);
                }
            } else if (section.equals("---INPUT---")) {
                inputLines.add(line);
            }
        }

        if (!snap.daemonAlive && !inputLines.isEmpty()) {
            populateSlotsFromProcInput(inputLines, snap);
        }
        return snap;
    }

    private static void parseStatusSlot(String s, Models.BridgeSnapshot snap) {
        String[] f = s.split("\\|", -1);
        if (f.length < 20) return;
        int id = parseInt(f[0], -1);
        if (id < 0 || id >= Models.MAX_SLOTS) return;
        Models.SlotInfo sl = snap.slots[id];
        sl.connected = f[1].equals("1");
        sl.evPath = f[2];
        sl.macDisplay = f[3];
        sl.uniq = f[4];
        sl.vidPid = f[5];
        sl.name = f[6];
        sl.ledCmd = parseInt(f[7], 0);
        sl.btn0 = parseInt(f[8], 0);
        sl.btn1 = parseInt(f[9], 0);
        sl.tl = parseInt(f[10], 0);
        sl.tr = parseInt(f[11], 0);
        sl.lx = parseInt(f[12], 0);
        sl.ly = parseInt(f[13], 0);
        sl.rx = parseInt(f[14], 0);
        sl.ry = parseInt(f[15], 0);
        sl.hatX = parseInt(f[16], 0);
        sl.hatY = parseInt(f[17], 0);
        sl.lastKey = parseInt(f[18], 0);
        sl.lastKeyVal = parseInt(f[19], 0);
    }

    private static final class RawDev {
        String bus = "", vid = "", pid = "", name = "", uniq = "", ev = "";
        boolean isGamepad;
    }

    private static void populateSlotsFromProcInput(List<String> lines, Models.BridgeSnapshot snap) {
        List<RawDev> found = new ArrayList<>();
        RawDev cur = new RawDev();
        lines.add("");
        for (String line : lines) {
            if (line.trim().isEmpty()) {
                if (cur.isGamepad && !cur.ev.isEmpty()
                        && (cur.bus.equals("0005") || cur.bus.equals("0003"))) {
                    found.add(cur);
                }
                cur = new RawDev();
                continue;
            }
            if (line.startsWith("I: ")) {
                cur.bus = extractToken(line, "Bus=");
                cur.vid = extractToken(line, "Vendor=");
                cur.pid = extractToken(line, "Product=");
            } else if (line.startsWith("N: Name=\"") && line.endsWith("\"")) {
                cur.name = line.substring(9, line.length() - 1);
            } else if (line.startsWith("U: Uniq=")) {
                cur.uniq = line.substring(8).trim();
            } else if (line.startsWith("H: Handlers=")) {
                for (String tok : line.substring(12).trim().split("\\s+")) {
                    if (tok.startsWith("event")) {
                        cur.ev = "/dev/input/" + tok;
                        break;
                    }
                }
            } else if (line.startsWith("B: KEY=")) {
                if (hasBtnGamepadBit304(line.substring(7).trim())) {
                    cur.isGamepad = true;
                }
            }
        }

        // Apply same pin order as x360w_bridge.c
        for (RawDev d : found) {
            int idx = -1;
            if (!d.uniq.isEmpty()) {
                for (int i = 0; i < Models.MAX_SLOTS; i++) {
                    if (!snap.slots[i].connected && d.uniq.equals(snap.pinnedUniq[i])) {
                        idx = i;
                        break;
                    }
                }
            }
            if (idx < 0) {
                for (int i = 0; i < Models.MAX_SLOTS; i++) {
                    if (!snap.slots[i].connected
                            && (snap.pinnedUniq[i].isEmpty() || snap.pinnedUniq[i].equals(d.uniq))) {
                        idx = i;
                        break;
                    }
                }
            }
            if (idx < 0) {
                for (int i = 0; i < Models.MAX_SLOTS; i++) {
                    if (!snap.slots[i].connected) { idx = i; break; }
                }
            }
            if (idx >= 0) {
                Models.SlotInfo sl = snap.slots[idx];
                sl.connected = true;
                sl.evPath = d.ev;
                sl.uniq = d.uniq;
                sl.macDisplay = d.bus.equals("0005") ? Models.reverseBtMac(d.uniq) : d.uniq;
                sl.vidPid = (d.vid + ":" + d.pid).toLowerCase(Locale.US);
                sl.name = d.name.isEmpty() ? "Gamepad" : d.name;
            }
        }
    }

    private static boolean hasBtnGamepadBit304(String hexWords) {
        String[] w = hexWords.split("\\s+");
        // On 32-bit ARM, each word is 32 bits, listed MSB-word first. Bit 304 -> word 9, bit 16.
        int fromRight = 304 / 32;
        if (w.length > fromRight) {
            try {
                long v = Long.parseLong(w[w.length - 1 - fromRight], 16);
                if ((v & (1L << (304 % 32))) != 0) return true;
            } catch (NumberFormatException ignored) {}
        }
        // Fallback for 64-bit word kernels: bit 304 -> word 4, bit 48.
        int fromRight64 = 304 / 64;
        if (w.length > fromRight64) {
            try {
                long v = Long.parseUnsignedLong(w[w.length - 1 - fromRight64], 16);
                if ((v & (1L << (304 % 64))) != 0) return true;
            } catch (NumberFormatException ignored) {}
        }
        return false;
    }

    private static String extractToken(String line, String prefix) {
        int i = line.indexOf(prefix);
        if (i < 0) return "";
        int s = i + prefix.length();
        int e = line.indexOf(' ', s);
        return (e < 0 ? line.substring(s) : line.substring(s, e)).trim();
    }

    public boolean enablePs3Mode(int deadzone, boolean grab, boolean verbose, int autoShutdownMin) {
        saveConfig(deadzone, grab, verbose, autoShutdownMin, false);
        return shell.exec("setsid /system/bin/sh " + DEVICE_DIR
                + "/x360w-mode.sh </dev/null >/dev/null 2>&1 &").ok;
    }

    public boolean enableAdbMode() {
        return shell.exec("setsid /system/bin/sh " + DEVICE_DIR
                + "/adb-mode.sh </dev/null >/dev/null 2>&1 &").ok;
    }

    public boolean setBluetooth(boolean on) {
        return shell.exec("svc bluetooth " + (on ? "enable" : "disable")).ok;
    }

    public boolean saveSlotOrder(String[] uniqs) {
        StringBuilder sb = new StringBuilder();
        sb.append("mkdir -p ").append(DEVICE_DIR).append(" && { ");
        for (int i = 0; i < Models.MAX_SLOTS; i++) {
            String u = (i < uniqs.length && uniqs[i] != null) ? uniqs[i].trim() : "";
            if (!u.isEmpty() && u.matches("[0-9A-Fa-f:._-]+")) {
                sb.append("echo ").append(i).append("=").append(u).append("; ");
            }
        }
        sb.append("} > ").append(DEVICE_DIR).append("/slots.conf; ")
          .append("P=$(cat ").append(PID_FILE).append(" 2>/dev/null); ")
          .append("[ -n \"$P\" ] && kill -HUP \"$P\" 2>/dev/null || true");
        return shell.exec(sb.toString()).ok;
    }

    public boolean saveConfig(int deadzone, boolean grab, boolean verbose, int autoShutdownMin, boolean reload) {
        String cmd = "mkdir -p " + DEVICE_DIR
                + " && printf 'DEADZONE=%d\\nGRAB=%d\\nVERBOSE=%d\\nAUTO_SHUTDOWN_MIN=%d\\n' "
                + deadzone + " " + (grab ? 1 : 0) + " " + (verbose ? 1 : 0) + " " + autoShutdownMin
                + " > " + DEVICE_DIR + "/config.conf";
        if (autoShutdownMin > 0) {
            cmd += "; WP=$(cat " + WD_PID_FILE + " 2>/dev/null); "
                    + "if [ -z \"$WP\" ] || ! kill -0 \"$WP\" 2>/dev/null; then "
                    + "setsid /system/bin/sh " + DEVICE_DIR + "/idle-watchdog.sh </dev/null >/dev/null 2>&1 & fi";
        }
        if (reload) {
            cmd += "; P=$(cat " + PID_FILE + " 2>/dev/null); [ -n \"$P\" ] && kill -HUP \"$P\" 2>/dev/null || true";
        }
        return shell.exec(cmd).ok;
    }

    public boolean pingPs3() {
        return shell.exec("touch " + PING_FILE
                + "; P=$(cat " + PID_FILE + " 2>/dev/null); [ -n \"$P\" ] && kill -HUP \"$P\" 2>/dev/null || true").ok;
    }

    public boolean setAutoStart(boolean enabled) {
        String installHook = "cp -f " + DEVICE_DIR + "/98-x360w-autostart.sh " + AUTOSTART_HOOK
                + " && chmod 0755 " + AUTOSTART_HOOK;
        if (enabled) {
            return shell.exec("touch " + DEVICE_DIR + "/autostart && " + installHook).ok;
        } else {
            return shell.exec("rm -f " + DEVICE_DIR + "/autostart").ok;
        }
    }

    public String readFallbackHome() {
        SuShell.Result r = shell.exec("cat " + FALLBACK_HOME_FILE + " 2>/dev/null");
        if (r.ok) {
            String s = r.output.trim();
            if (s.matches("[A-Za-z0-9._$]+/[A-Za-z0-9._$]+")) return s;
        }
        return DEFAULT_FALLBACK_HOME;
    }

    public boolean setDefaultHome(boolean self) {
        String target = self
                ? "dev.binh.xboxps3bridge/.MainActivity"
                : readFallbackHome();
        return shell.exec("cmd package set-home-activity " + target).ok;
    }

    public void rebootDevice() {
        shell.exec("svc power reboot 2>/dev/null || reboot");
    }

    public void shutdownDevice() {
        shell.exec("printf 'x360w_bridge' > /sys/power/wake_unlock 2>/dev/null; "
                + "svc power shutdown 2>/dev/null || reboot -p");
    }

    public String readLog(int tailLines, String emptyFallback) {
        SuShell.Result r = shell.exec("tail -n " + tailLines + " " + LOG_FILE + " 2>/dev/null");
        if (!r.ok || r.output.trim().isEmpty()) return emptyFallback;
        return r.output;
    }

    public void clearLog() {
        shell.exec(": > " + LOG_FILE + " 2>/dev/null");
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable t) { return def; }
    }
}
