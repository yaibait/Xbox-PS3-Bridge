# Android → PS3 CFW Multi-Xbox Bridge (`x360w_bridge`)

🇻🇳 **[Tiếng Việt](README.vi.md)** · 🤖 **[AI Agent Porting Guide](AGENTS.md)**

Turn a rooted Android phone (no custom kernel or ROM rebuild required) into a dedicated **4-player Xbox Bluetooth-to-USB receiver** for a **PS3 running CFW** (with `PS3xPAD`) — or any Linux PC (`xpad`).

```text
  Up to 4× Xbox BT controllers (045e:02fd, etc.)
                 │  Bluetooth Classic HID (/dev/input/event*)
                 ▼
  ┌──────────────────────────────────────────────┐
  │ Rooted Android (reference: Nexus 5 / LOS 15.1│
  │ stock Linux 3.4 kernel, Magisk 30.6)         │
  │  • x360w_bridge (C daemon, FunctionFS v1)    │
  │  • Xbox PS3 Bridge app (EN / VI, optional    │
  │    default Home launcher)                    │
  └──────────────────────────────────────────────┘
                 │  Single USB cable
                 │  Emulated Xbox 360 Wireless Receiver (045e:0719)
                 ▼
  PS3 CFW (Cobra + PS3xPAD v0.8)  or  Linux PC (xpad)
```

> **Want to adapt this to a different Android phone?** Point your coding agent at **[AGENTS.md](AGENTS.md)** — it contains the full discovery checklist, `android_usb` vs `ConfigFS` porting guide, kernel FunctionFS quirks, `PS3xPAD` wire protocol, and verification workflow.

---

## Features

- **4-player single-cable USB output (`045e:0719`):** Emulates an Xbox 360 Wireless Receiver over Linux `FunctionFS` v1 without `f_hid` or `libcomposite`. Exposes 7 interfaces (4 active `ff/5d/81` + 3 dummy `ff/5d/82`) using distinct logical endpoint indices `1..14` so `dwc3` assigns the exact odd physical endpoints `0x81/0x01`, `0x83/0x03`, `0x85/0x05`, `0x87/0x07` expected by `PS3xPAD`.
- **No kernel rebuild on stock Nexus 5 (Linux 3.4):** Built around the real `f_fs.c` and `dwc3` quirks of Qualcomm MSM8974 kernel 3.4 (dedicated `ep0` thread because 3.4 `ep0` lacks `.poll()`, serialized IN writes & time-sliced 1024-byte OUT reads for shared completions, `epX` reopen on `ENABLE`/`ENODEV`, `DWC3_EP_BUSY` pacing gap).
- **Low-latency input tuned for `PS3xPAD`:**
  - Runs at `nice -10`.
  - **8-bit PS3 analog jitter filter:** `PS3xPAD` keeps only the high byte of each 16-bit stick axis; `x360w_bridge` drops sub-LSB and 1-LSB boundary jitter (`abs(delta) < 256` on sticks, `< 2` on triggers) while always transmitting exact center (`0`) and full-deflection extremes.
  - **Button priority over analog pacing:** Button/D-Pad updates bypass analog throttling (`8 ms` min interval, `2 ms` gap) while analog-only updates are paced at `16 ms` (~62.5 Hz) to avoid overflowing `PS3xPAD`'s 10-slot FIFO `ringbuf`.
  - **Automatic retry & `SYN_DROPPED` resync:** Failed/timed-out USB writes retain the dirty report (no stuck button releases), reopen the endpoint after 3 consecutive failures, and resync from `EVIOCGKEY`/`EVIOCGABS` on `SYN_DROPPED`.
- **Seamless hot-plug & reconnect handling:**
  - Scans `/dev/input/event*` every `250 ms` and pins Player 1–4 slots by controller MAC (`slots.conf`).
  - **25-second soft-detach grace period:** On a sudden Bluetooth drop, immediately sends a neutral (all-zero) report so nothing sticks, while keeping the virtual 360W slot alive for 25 s so PS3 does not unregister the controller or interrupt gameplay if it reconnects quickly. (Reordering slots, unplugging USB, stopping the daemon, or tapping **Ping PS3** immediately sends `08 00`.)
  - Retries `08 80` presence up to 5 times (`0, 0.5, 1.5, 2.5, 3.5 s`) until the host sends an LED ACK (`00 00 08 4x`), with a `20 ms` settle window for `PS3xPAD` LDD registration.
  - Ignores uninitialized `0/65535` stick values on fresh `uhid` attach so sticks never slam to `-32768`.
  - Optional `EVIOCGRAB` (enabled by default) prevents controllers from navigating Android's UI while playing.
- **Companion Android app (`dev.binh.xboxps3bridge`, ~145 KB, zero Gradle/AndroidX):**
  - **English (default) & Vietnamese** UI with an in-app switcher (`Auto / English / Tiếng Việt`) in **Settings**.
  - **Auto-enables PS3 mode on launch** by default (tap **SWITCH TO ADB** to pause for the session, or toggle off in **Settings**).
  - Live P1–P4 cards with MAC, VID:PID, `eventX`, host LED badge, custom nicknames, and live `▲` / `▼` slot reordering (`SIGHUP`).
  - 20 Hz live **Test Input** canvas visualizer (sticks + deadzone ring, LT/RT, LB/RB, D-Pad, A/B/X/Y with `× ○ □ △` hints, Start/Select/PS, and raw scan code readout; includes Android-event fallback in ADB mode).
  - Live deadzone slider (`0–8000`), `EVIOCGRAB` & verbose toggles, early Magisk `service.d` auto-start toggle, idle auto-shutdown picker (`Off / 1m / 5m / 10m / 15m / 30m`), system escape hatches (`System Settings`, `Magisk`, `Stock Launcher`, `Home: This App`, `Reboot`, `Power Off`), **Reinstall binary**, built-in PS3 guide, and daemon log viewer.
  - Uses a single persistent `su` shell (`SuShell.java`) to work under `SELinux Enforcing` without Magisk toast spam.
- **Optional dedicated appliance mode (fully reversible):**
  - Auto power-on when PS3 supplies 5V USB (`fastboot oem off-mode-charge 0` on supported bootloaders).
  - Auto power-off when 5V USB power is removed and idle (`idle-watchdog.sh`, pauses while powered to prevent reboot loops, holds `x360w_idle` wakelock only while counting down so deep sleep cannot delay shutdown).
  - Default Home launcher + reversible app disabling (`pm disable-user --user 0`, preserves all app data).

## Verified Reference Hardware

| Component | Tested Configuration |
|---|---|
| Android device | Google Nexus 5 (`hammerhead`, D821, bootloader `HHZ20h` unlocked) |
| ROM / Kernel | LineageOS `15.1` (Android 8.1, API 27), stock kernel `3.4.0` (`armv7l`) |
| Root | Magisk 30.6 (`SELinux Enforcing`) |
| Bluetooth controllers | Genuine Xbox One S (`045e:02fd`, BT Classic `v9.03`) and OEM/3rd-party `045e:02fd` pads (tested 2 simultaneous players) |
| Wired controller | Original Xbox One pad (no BT) plugged directly into PS3's 2nd USB port |
| Target hosts | PS3 CFW (Cobra + `PS3xPAD` v0.8) and Linux host (`xpad` + `joydev`) |

> Tested on Nexus 5 over 1+ hour PS3 sessions with `avg=0–1 ms`, `max=5–16 ms` USB write latency and `0` USB errors/timeouts/BT crashes.

---

## Repository Structure

```text
.
├── x360w_bridge.c               # Self-contained C daemon (FunctionFS v1 + evdev bridge)
├── Makefile                     # Builds native daemon + signed APK (no Gradle)
├── app/
│   ├── AndroidManifest.xml      # Launcher + HOME activity (API 27)
│   ├── res/
│   │   ├── values/strings.xml   # English UI strings (default)
│   │   ├── values-vi/strings.xml# Vietnamese UI strings
│   │   ├── values/styles.xml    # Dark OLED theme
│   │   ├── drawable/            # Adaptive icon vector assets
│   │   └── mipmap-anydpi-v26/   # Adaptive icon definition
│   └── src/dev/binh/xboxps3bridge/
│       ├── MainActivity.java    # UI, tabs, settings, language switcher, Home logic
│       ├── BridgeRepo.java      # Root polling, asset extraction, config/slot I/O
│       ├── SuShell.java         # Persistent root shell
│       ├── GamepadView.java     # Live Canvas controller visualizer
│       ├── Models.java          # Snapshot/slot structs & keycode hints
│       └── Ui.java              # Programmatic view/drawable helpers
├── scripts/
│   ├── x360w-mode.sh            # Stops adbd, starts daemon, switches USB to 045e:0719
│   ├── adb-mode.sh              # Stops daemon, restores ADB USB VID:PID (18d1:4ee7)
│   ├── idle-watchdog.sh         # Unplugged idle auto-shutdown watchdog (polls every 5s)
│   ├── 98-x360w-autostart.sh    # Magisk service.d boot hook (watchdog + optional PS3 mode)
│   ├── kiosk-setup.sh           # Optional reversible appliance mode setup
│   └── kiosk-restore.sh         # Reverts kiosk-setup.sh using recorded package list
├── README.md                    # English documentation
├── README.vi.md                 # Vietnamese documentation
└── AGENTS.md                    # Guide for AI agents porting to another device
```

---

## Prerequisites & Build

You need a Linux/macOS host with:
- **Android SDK** (`build-tools`, `platforms/android-*`)
- **Android NDK** (for `armv7a-linux-androideabi27-clang`, or `aarch64-linux-android*-clang` on ARM64)
- **JDK 11+** (`javac` and `keytool`, e.g. system JDK or Android Studio's JBR)
- **Python 3** (used by `Makefile` to append `classes.dex` into the APK)
- **`adb`** (and `fastboot` if configuring `off-mode-charge`)

The `Makefile` auto-detects the latest installed NDK, `build-tools`, `android.jar`, and `javac` under `~/Android/Sdk`. Override any variable on the command line or inside a gitignored `local.mk`:

```makefile
# Example local.mk (ignored by git)
ADB := adb -s YOUR_DEVICE_SERIAL
# TARGET_CC := aarch64-linux-android28-clang
```

Build and install:

```bash
make check     # verify SDK, NDK, compiler, and javac paths
make build     # compile x360w_bridge
make apk       # package & sign xbox-ps3-bridge.apk (embeds daemon + scripts)
make push      # push daemon & scripts to /data/local/x360w/
make install   # push + apk + adb install -r xbox-ps3-bridge.apk
```

---

## Setup Guide

### 1. PS3 CFW (one-time)

1. Download **`PS3xPAD` v0.8** (from `aldostools/PS3xPAD`) and copy `plugins/ps3xpad/` to `/dev_hdd0/plugins/ps3xpad/`.
2. Add the plugin line to `/dev_hdd0/boot_plugins.txt` (requires Cobra enabled):
   ```text
   /dev_hdd0/plugins/ps3xpad/xpad_vsh.sprx
   ```
3. **Strongly recommended for low latency** — edit `/dev_hdd0/plugins/ps3xpad/xpad_settings.txt`:
   ```ini
   RUMBLE = 0
   RESPONSE_TIME = 2
   ```
   *(Default `RESPONSE_TIME = 10` causes `PS3xPAD`'s 10-slot FIFO ring buffer to back up during heavy PS3 game load spikes. You can also decrease it live with `START + SELECT + L1` and save with `START + SELECT + ○`. If a demanding game shows slight FPS hitching at `1–2`, try `3–4`.)*
4. Reboot the PS3 (you should see the `XPAD Loaded` notification on XMB).
5. *(Optional — original Xbox One controller without Bluetooth)*: plug a micro-USB cable straight into the PS3's second USB port (`045e:02d1` works out of the box; for `045e:02dd`, add `0x045e,0x02dd,Microsoft X-Box One pad,XTYPE_XBOXONE` to `xpad_devices.txt`).

### 2. Android Device (everyday use)

1. Run `make install` while USB debugging is enabled.
2. Open **Xbox PS3 Bridge** and tap **Grant** on the Magisk Superuser prompt (once).
3. Tap **+ Pair** to pair your Xbox Bluetooth controllers (up to 4). Use `▲` / `▼` to reorder P1–P4.
4. The app **automatically enables PS3 mode on launch** — connect the USB cable to your PS3 and play.
5. To switch back to ADB or use the phone for something else:
   - **Temporary pause (current session):** tap **SWITCH TO ADB (STOP PS3)**. It stays in ADB even if you open Settings/Magisk and return.
   - **Disable permanently:** open **Settings** → toggle off **Auto-enable PS3 when app opens**.

> **Safe PC test (auto-restores ADB after 30 s):**
> ```bash
> adb shell 'su -c "setsid /system/bin/sh /data/local/x360w/x360w-mode.sh --timeout 30 --verbose </dev/null >/dev/null 2>&1 &"'
> ```
> On a Linux host, `lsusb` will show `045e:0719 Microsoft Corp. Xbox 360 Wireless Adapter` and connected controllers will appear as `/dev/input/js0` … `/dev/input/js3`.

---

## Optional Tuning & Appliance Mode

### A. Bluetooth Latency Tuning (recommended for 2+ controllers)

On older combo Wi-Fi/BT chips (such as Nexus 5's `BCM4335C0`), two default behaviors cause heavy latency spikes:
1. **Wi-Fi 2.4 GHz contention:** Even when disconnected, Android scans every ~15 s on the shared 2.4 GHz antenna. Disable Wi-Fi while using the phone as a PS3 adapter (`svc wifi disable`).
2. **Default 500 ms HID Sniff Subrating (SSR):** In Android 8.1 Fluoride (`bta_hh_utils.cc`), controllers without an SDP `HIDSSRHostMaxLatency` entry are saved as `HidSSRMaxLatency = 65535` and silently assigned a **500 ms** SSR ceiling when entering `SNIFF2` after 30 s.

To disable SSR for paired controllers (reversible, **stop Bluetooth first** so `com.android.bluetooth` does not overwrite your edits):

```bash
adb shell su <<'EOF'
cp -f /data/misc/bluedroid/bt_config.conf /data/adb/bt_config.conf.bak
svc wifi disable
svc bluetooth disable
sleep 2
sed -i 's/^HidSSRMaxLatency = 65535$/HidSSRMaxLatency = 0/g; s/^HidSSRMinTimeout = 65535$/HidSSRMinTimeout = 0/g' /data/misc/bluedroid/bt_config.conf
cp -f /data/misc/bluedroid/bt_config.conf /data/misc/bluedroid/bt_config.bak
chown bluetooth:bluetooth /data/misc/bluedroid/bt_config.conf /data/misc/bluedroid/bt_config.bak
chmod 0660 /data/misc/bluedroid/bt_config.conf /data/misc/bluedroid/bt_config.bak
restorecon /data/misc/bluedroid/bt_config.conf /data/misc/bluedroid/bt_config.bak 2>/dev/null || true
svc bluetooth enable
dumpsys deviceidle whitelist +dev.binh.xboxps3bridge
dumpsys deviceidle whitelist +com.android.bluetooth
EOF
```
*(Re-run after pairing any new controller. To restore, disable Bluetooth and copy `/data/adb/bt_config.conf.bak` back with `bluetooth:bluetooth` `0660`.)*

### B. Dedicated Appliance Mode (Home launcher + auto-shutdown + debloat)

> **Back up your `boot` partition first** if you plan to touch bootloader flags:
> ```bash
> adb shell 'su -c "dd if=/dev/block/platform/msm_sdcc.1/by-name/boot of=/data/local/tmp/boot_bak.img && chmod 0644 /data/local/tmp/boot_bak.img"'
> adb pull /data/local/tmp/boot_bak.img backup_boot.img
> adb shell 'su -c "rm -f /data/local/tmp/boot_bak.img"'
> ```

1. **Auto-boot when PS3 powers on (Nexus 5 / Qualcomm fastboot):**
   ```bash
   adb reboot bootloader
   fastboot oem off-mode-charge 0
   fastboot reboot
   ```
   *(Revert with `fastboot oem off-mode-charge 1`. Note: Nexus 5 `HHZ20h` prints an empty string for `fastboot getvar off-mode-charge`; verify by shutting down and plugging in USB.)*

2. **Set as default Home, disable unused apps (data kept), and start the 10-min idle watchdog:**
   ```bash
   adb push scripts/kiosk-setup.sh /data/local/tmp/
   adb push scripts/kiosk-restore.sh /data/local/tmp/
   adb shell 'su -c "mv -f /data/local/tmp/kiosk-*.sh /data/local/x360w/ && chmod 0755 /data/local/x360w/kiosk-*.sh && sh /data/local/x360w/kiosk-setup.sh"'
   ```
   - `kiosk-setup.sh` dynamically records every disabled third-party and system package to `/data/local/x360w/disabled-pkgs.txt` and saves your previous launcher to `/data/local/x360w/fallback-home.conf`.
   - Pass `EXTRA_KEEP_PKGS="com.foo.bar com.baz.qux"` to keep extra third-party apps enabled.
   - Keeps `Settings`, `Bluetooth`, `PrintSpooler` / `bips` / `printservice.recommendation` (prevents *Connected devices* ANR on LineageOS 15.1), `Magisk`, `WebView`, `SystemUI`, and your fallback launcher.

3. **Revert appliance mode completely:**
   ```bash
   adb shell 'su -c "sh /data/adb/x360w-kiosk-restore.sh"'
   ```

### C. Broken Power Button (LineageOS Volume-Key Wake)

```bash
adb shell 'su -c "content insert --uri content://lineagesettings/system --bind name:s:volume_wake_screen --bind value:i:1"'
```
*(Double-tap status bar to sleep is `double_tap_sleep_gesture = 1`. Stock Nexus 5 kernel 3.4 powers off the touchscreen digitizer during sleep, so double-tap-to-wake is not available without a custom kernel.)*

---

## Troubleshooting & Reading Daemon Stats

Each run writes `/data/local/tmp/x360w_bridge.log` (also viewable in the app's **Settings** tab) and rotates the previous session to `/data/local/tmp/x360w_bridge.prev.log`. Errors, `SYN_DROPPED`, `ATTACH`/`DETACH`, `TX presence`, and `RX LED` are always logged with `[+s.ms]` timestamps even when verbose mode is off.

On shutdown, each active slot prints:

```text
[slot 1] stats ev=26872 drop=14210 burst=0 tx_ok=12662 btn=840 q_max=15ms avg=1ms max=16ms gt20=0 eintr=0 err=0
```

| Field | Meaning |
|---|---|
| `ev` | Total `SYN_REPORT` frames read from `evdev` |
| `drop` | Sub-LSB analog jitter frames filtered out before USB |
| `burst` | Times `≥ 4` `SYN_REPORT` frames arrived in a single `read()` (high values point to Bluetooth RF interference/retransmissions) |
| `tx_ok` / `btn` | Successful USB IN packets / button-priority packets |
| `q_max` | Max time (ms) a report waited inside `x360w_bridge` before `write()` |
| `avg` / `max` / `gt20` | USB `write()` latency (ms) and count `≥ 20 ms` |
| `eintr` / `err` | USB `write()` timeouts (`200 ms`) and I/O errors |

- If `avg` is `0–2 ms`, `eintr=0`, `burst=0`, yet PS3 feels laggy → lower `RESPONSE_TIME` in `PS3xPAD`'s `xpad_settings.txt` (default `10` → `2`) and set `RUMBLE = 0`.
- If `burst` is high → verify Wi-Fi is off, move the Android device away from the PS3 chassis/router (full cable length), check controller batteries, and verify `HidSSRMaxLatency = 0`.
- If `eintr` is high → ensure `PS3xPAD` is actually loaded (`XPAD Loaded` notification) and tap **Ping PS3** in the app.
- If a third-party controller has swapped/missing buttons → open **Test Input**, press the button, note **Last raw key**, and update `apply_key()` in `x360w_bridge.c`.

---

## Known Limitations

- **No Bluetooth force feedback (rumble):** Stock Linux 3.4 `hid-generic` lacks `EV_FF` and `/dev/hidraw*`.
- **No PS2 ISO/Classics support:** `PS3xPAD` VSH mode works on XMB and PS3 games only.
- **Residual latency floor:** `PS3xPAD` runs on a PS3 VSH thread sharing the PPU with the game, and stock Android 8.1 `bluetooth.default.so` still enters `BTA_DM_PM_SNIFF2` (`18.75–33.75 ms`) after 30 s.
- **Do not update Xbox One S (`045e:02fd`) firmware to 5.x** if staying on Android 8.1 — firmware 5.x switches the controller from Bluetooth Classic to BLE, which breaks compatibility on older Android BT stacks.
- **Non-Nexus-5 devices:** `scripts/x360w-mode.sh` and `scripts/adb-mode.sh` target legacy `android_usb` (`/sys/class/android_usb/android0`). Override `/data/local/x360w/device.conf` or follow **[AGENTS.md](AGENTS.md)** to port to newer `ConfigFS` (`/config/usb_gadget/g1`) and `FunctionFS` v2 devices.
