# AGENTS.md — Porting & Customizing `x360w_bridge` for Another Device

This file is written for AI coding agents helping a user adapt, troubleshoot, or extend this repository for their own rooted Android device, Bluetooth controllers, or PS3 CFW setup.

## 1. Project Overview

`x360w_bridge` turns a rooted Android device into a **4-slot Xbox 360 Wireless Receiver (`045e:0719`)** over USB `FunctionFS`, bridging Bluetooth/USB gamepads from `/dev/input/event*` to a **PS3 CFW running `PS3xPAD`** (or a Linux host running `xpad`).

The reference target is **Google Nexus 5 (`hammerhead`, D821, LineageOS 15.1, Android 8.1 / API 27, stock Linux 3.4 kernel, `armv7l`, Magisk 30.6, SELinux Enforcing)**. Everything works **without** rebuilding the kernel or modifying `/system`.

### Repository Map

| Path | Role |
|---|---|
| `x360w_bridge.c` | Single-file C daemon: `FunctionFS` v1 descriptors, `ep0`/`IN`/`OUT` worker threads, `evdev` scanner/reader, 8-bit PS3 jitter filter, button-priority pacing, 25 s soft-detach grace period, atomic status snapshot (`/data/local/tmp/x360w_status.txt`). |
| `Makefile` | Builds `x360w_bridge` (NDK `clang`) and signed `xbox-ps3-bridge.apk` (`aapt2` + `javac` + `d8` + `zipalign` + `apksigner`, no Gradle/AndroidX). Includes optional gitignored `local.mk`. |
| `app/src/dev/binh/xboxps3bridge/MainActivity.java` | 3-tab dark UI (`Controllers`, `Test Input`, `Settings`), auto-PS3-on-launch, in-app `Auto/EN/VI` language switcher, Home launcher escape hatches. |
| `app/src/dev/binh/xboxps3bridge/BridgeRepo.java` | Polls device state, extracts embedded binary/scripts from `assets/`, edits `config.conf` / `slots.conf`, reads `fallback-home.conf`. |
| `app/src/dev/binh/xboxps3bridge/SuShell.java` | Single persistent `su` root shell (avoids Magisk toast spam; works under SELinux Enforcing). |
| `app/res/values/strings.xml` & `values-vi/strings.xml` | English (default) and Vietnamese UI strings. |
| `scripts/x360w-mode.sh` | Stops `adbd`, launches `x360w_bridge`, switches USB gadget to `045e:0719`. Reads optional `/data/local/x360w/device.conf` and `config.conf`. Supports `--timeout N`, `--verbose`, `--no-grab`, `--deadzone N`. |
| `scripts/adb-mode.sh` | Disables USB gadget first (unblocks pending FFS I/O), kills daemon, releases wakelock, restores ADB VID:PID (`18d1:4ee7` or `device.conf`) and starts `adbd`. |
| `scripts/idle-watchdog.sh` | Polls every 5 s; pauses while 5V power is present (`usb`/`ac`/`wireless` online) to avoid reboot loops with `off-mode-charge=0`; acquires `x360w_idle` wakelock only during countdown; shuts down cleanly on expiry. |
| `scripts/98-x360w-autostart.sh` | Magisk `service.d` hook: always starts `idle-watchdog.sh`; starts `x360w-mode.sh` only if `/data/local/x360w/autostart` exists and no bridge is already running. |
| `scripts/kiosk-setup.sh` & `scripts/kiosk-restore.sh` | Generic reversible appliance setup/restore using `pm disable-user --user 0`. Saves disabled packages to `/data/local/x360w/disabled-pkgs.txt` and stock launcher to `/data/local/x360w/fallback-home.conf`. |

---

## 2. Hard Safety & Operational Rules

1. **Never bypass permission or root prompts.** Do not tamper with `magisk.db`, grant root programmatically, or simulate taps on Superuser/confirmation dialogs. Ask the user to tap **Grant**.
2. **Never modify `/system` or `/vendor` directly**, and **never disable thermal throttling** (`thermal-engine*`, `msm_thermal`, etc.). Keep all tuning reversible.
3. **Never switch USB to `045e:0719` without `--timeout N` (e.g. `20–30 s`) during testing** until you have confirmed `adb-mode.sh` restores ADB cleanly and the user can also tap **SWITCH TO ADB** on the touchscreen.
4. **Back up the `boot` partition** before changing bootloader flags (`off-mode-charge`) or patching ramdisk via Magisk `overlay.d`. Add backups to `.gitignore` (never commit them).
5. **Preserve user data when debloating:** always use `pm disable-user --user 0`, never `pm uninstall`, and record every disabled package in `disabled-pkgs.txt`.
6. **Keep print services enabled on LineageOS / AOSP:** disabling `com.android.printspooler`, `com.android.bips`, or `com.android.printservice.recommendation` caused a 6.46 s ANR when opening *Settings → Connected devices* (Bluetooth) on LineageOS 15.1.
7. **Always check Bluetooth `bt_config.conf` safely:** stop Bluetooth (`svc bluetooth disable`) before editing, update `bt_config.bak` if present, preserve `bluetooth:bluetooth` ownership, mode `0660`, and SELinux context (`restorecon`), and keep a backup in `/data/adb/`.
8. **Do not commit personal identifiers:** keep device serials in `local.mk` (gitignored), and never commit MAC addresses, `bt_config.conf` link keys, or personal third-party package lists.
9. **Watch `MainActivity` auto-start when running `adb install -r`:** once the app is the default Home launcher and has root, waking/pressing Home triggers PS3 mode automatically and drops USB ADB. Always pass `timeout 6` around post-install `adb shell` commands and remind the user to tap **SWITCH TO ADB** if they need ADB back.
10. **Warn the user not to update Xbox One S (`045e:02fd`) firmware to 5.x** on Android ≤ 10 stacks without working BLE gamepad support (5.x switches from BT Classic to BLE).

---

## 3. Target Device Discovery Checklist

Before editing any file for a new user's device, run this read-only probe over ADB:

```bash
adb shell su <<'EOF'
echo "=== DEVICE ==="
getprop ro.product.model; getprop ro.product.device; getprop ro.build.version.release
getprop ro.build.version.sdk; getprop ro.product.cpu.abi; uname -a; getenforce

echo "=== USB GADGET ==="
echo "configfs=$(getprop sys.usb.configfs) controller=$(getprop sys.usb.controller) config=$(getprop sys.usb.config)"
ls -la /sys/class/android_usb/android0/ 2>/dev/null | head -n 20
for f in idVendor idProduct bcdDevice bDeviceClass functions iManufacturer iProduct state; do
  [ -r "/sys/class/android_usb/android0/$f" ] && echo "  android0/$f=$(cat /sys/class/android_usb/android0/$f)"
done
ls -la /config/usb_gadget/ /config/usb_gadget/g1/ /config/usb_gadget/g1/functions/ 2>/dev/null | head -n 30
ls -la /dev/usb-ffs/ /dev/usb-ffs/adb/ 2>/dev/null
ls -la /sys/class/udc/ 2>/dev/null
cat /sys/class/udc/*/maximum_speed 2>/dev/null

echo "=== INPUT & BT ==="
cat /proc/bus/input/devices | grep -E '^[INUH]:|^$'
ls -la /dev/hidraw* /dev/uinput /dev/uhid 2>/dev/null
grep -E '^\[|Name =|HidSSR|HidVersion' /data/misc/bluedroid/bt_config.conf 2>/dev/null | head -n 40
echo "wifi_on=$(settings get global wifi_on)"

echo "=== POWER & HOME ==="
for f in /sys/class/power_supply/*/online; do echo "  $f=$(cat $f 2>/dev/null)"; done
cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.HOME
dumpsys power | grep mLastUserActivityTime | head -n 2
EOF
```

Also inspect the UDC's physical endpoint count if available (e.g. `dmesg | grep -iE 'dwc3|ci_hdrc|musb|udc|endpoints'`). You need **at least 7 IN + 7 OUT** physical endpoints for the unmodified 7-interface layout (or adapt the descriptor layout if the UDC has fewer — see Section 5).

---

## 4. `PS3xPAD` Wire Protocol Contract (Do Not Break)

Verified directly against `aldostools/PS3xPAD` (`src/main.c`, `src/ControlStruct.h`, `releases/ps3xpad_0.8.zip`) and Linux `drivers/input/joystick/xpad.c`:

- **USB device descriptor:** `idVendor = 0x045e`, `idProduct = 0x0719`, `bDeviceClass = 0xFF`, `bDeviceSubClass = 0xFF`, `bDeviceProtocol = 0xFF`.
- **Physical endpoint addresses (critical):** `PS3xPAD` scans static descriptors and **hardcodes odd IN endpoints `0x81, 0x83, 0x85, 0x87`**, stripping bit 7 (`&= 0x0f`) to open OUT endpoints `0x01, 0x03, 0x05, 0x07`. Vendor-specific `0x21` HID descriptors are ignored.
  - Because `dwc3` autoconfig assigns sequential endpoint numbers per interface, `x360w_bridge.c` exposes **7 interfaces** (`0..6`): even interfaces (`0, 2, 4, 6`) have `bInterfaceProtocol = 0x81` (gamepads 1–4 → physical `0x81/0x01`, `0x83/0x03`, `0x85/0x05`, `0x87/0x07`), odd interfaces (`1, 3, 5`) are dummy `0x82` audio interfaces (`0x82/0x02`, `0x84/0x04`, `0x86/0x06`).
  - Always verify the actual wire endpoint addresses on a Linux host using `lsusb -d 045e:0719 -v | grep -E 'bInterfaceNumber|bInterfaceProtocol|bEndpointAddress'`.
- **`SET_CONFIGURATION` quirk:** `PS3xPAD` calls `cellUsbdSetConfiguration(..., 1)` **4 times** in a row (once per endpoint) on attach. Keep `ENABLE_SETTLE_MS` (40 ms) and generation tracking (`g_usb_gen`) so endpoints are reopened cleanly after the burst.
- **Presence packets (IN, 2 bytes):** `{0x08, 0x80}` = controller connected; `{0x08, 0x00}` = disconnected. Sending duplicate `08 80` while already registered is a safe no-op in both `PS3xPAD` and Linux `xpad`.
- **Input report (IN, 29 bytes, `wMaxPacketSize = 32`):**
  - `out[0..5] = {0x00, 0x01, 0x00, 0xF0, 0x00, 0x13}` (`0x13 = 19 = sizeof(XBOX360W_IN_REPORT)`).
  - `out[6]` = D-Up/Down/Left/Right (bits 0–3), Start (4), Back (5), L3 (6), R3 (7).
  - `out[7]` = LB (0), RB (1), Xbox/PS (2), A (4), B (5), X (6), Y (7).
  - `out[8..9]` = LT, RT (`0..255`).
  - `out[10..17]` = `lx, ly, rx, ry` signed 16-bit little-endian (`+Y` is up). Note: PS3 is big-endian and `PS3xPAD` masks `(val - 0x80) & 0x00FF`, so **only the high byte** (`out[11], out[13], out[15], out[17]`) is used on PS3.
- **Host OUT packets:**
  - Inquiry (`n >= 4`): `08 ?? 0f c0` → reply with current presence + report.
  - LED (`n >= 4`): `00 00 08 4x` → `x` is pattern (`0x42..0x45` Linux `xpad`, `0x46..0x49` `PS3xPAD`, `0x40` off). Marks `host_acked = true` and stops presence retries.
- **PS3 FIFO ring buffer:** `PS3xPAD` has `RINGBUF_SIZE = 10` per slot and pops **only 1 packet** per `RESPONSE_TIME` ms (default `10`). Never remove analog pacing (`ANALOG_MIN_INTERVAL_MS = 16`) or jitter filtering unless `PS3xPAD` is known to drain faster, or rapid movement will cause 150–500 ms FIFO lag or dropped release packets.

---

## 5. How to Port to a New Device

### A. CPU Architecture & Android SDK
- Check `ro.product.cpu.abi`:
  - `armeabi-v7a`: default `TARGET_CC ?= armv7a-linux-androideabi27-clang`.
  - `arm64-v8a`: set `TARGET_CC := aarch64-linux-android<API>-clang` (e.g. `28` or `29`) in `local.mk`.
  - Keep `MIN_API` in `Makefile` aligned with `app/AndroidManifest.xml` (`android:minSdkVersion`).
- Do **not** pass `-bootclasspath android.jar` to `javac`; use `-source 11 -target 11 -classpath $(ANDROID_JAR)` and let `d8 --min-api` desugar lambdas.
- Keep `package="dev.binh.xboxps3bridge"` if upgrading an existing install so Magisk root grants and Home state stay intact.

### B. Legacy `android_usb` Devices (`sys.usb.configfs=0`, kernel 3.4–3.10)
- Create `/data/local/x360w/device.conf` with the device's original ADB identifiers captured in Section 3:
  ```sh
  USB_DIR=/sys/class/android_usb/android0
  FFS_DIR=/dev/usb-ffs/adb
  ADB_VID=xxxx
  ADB_PID=yyyy
  ADB_MANUF="Vendor"
  ADB_PROD="Model"
  ```
- Keep all existing `FunctionFS` v1 workarounds in `x360w_bridge.c` (distinct logical EPs `1..14`, dedicated `usb_ep0_thread`, serialized IN thread, time-sliced 1024-byte OUT thread, close/reopen `epX` on `ENABLE`/`ENODEV`, `TX_MIN_GAP_MS = 2`).

### C. Modern `ConfigFS` Devices (`sys.usb.configfs=1`, kernel 3.18 / 4.x / 5.x+)
Replace the `android_usb` writes inside `scripts/x360w-mode.sh` and `scripts/adb-mode.sh` (do not rewrite the daemon core):
1. Record the original `/config/usb_gadget/g1/{idVendor,idProduct,bDeviceClass,bDeviceSubClass,bDeviceProtocol}`, `configs/b.1/*` symlinks, `UDC`, and `sys.usb.config`.
2. In `x360w-mode.sh`:
   - `setprop sys.usb.config none` (or `stop adbd` + `echo "" > /config/usb_gadget/g1/UDC`).
   - Ensure `functions/ffs.adb` exists and is mounted at `/dev/usb-ffs/adb` (`mount -t functionfs adb /dev/usb-ffs/adb` if unmounted).
   - Remove other symlinks in `configs/b.1/` and link `functions/ffs.adb` into `configs/b.1/f1`.
   - Start `x360w_bridge --ffs-dir /dev/usb-ffs/adb` and wait for `ep14`.
   - Write `0x045e` → `idVendor`, `0x0719` → `idProduct`, `0xFF` → `bDeviceClass/SubClass/Protocol`.
   - Write `$(getprop sys.usb.controller)` → `UDC`.
3. In `adb-mode.sh`:
   - Write `""` → `UDC` first (unblocks FFS I/O), stop `x360w_bridge`, restore original `idVendor/idProduct/bDeviceClass/SubClass/Protocol`, restore `configs/b.1/` symlinks, restore `UDC`, and `setprop sys.usb.config adb` (or `start adbd`).
4. In `BridgeRepo.java` line 78 (`pollSnapshot`), update `U=/sys/class/android_usb/android0` to read `idVendor`/`idProduct` from `/config/usb_gadget/g1` and USB state from `/sys/class/udc/$CTRL/state` (normalize `configured`/`not attached` to uppercase).
5. **If `ffs_write_descriptors()` returns `-EINVAL` on kernel 4.x+/5.x+ (especially SuperSpeed `dwc3`):** upgrade `ffs_write_descriptors()` from `FUNCTIONFS_DESCRIPTORS_MAGIC` (v1) to `FUNCTIONFS_DESCRIPTORS_MAGIC_V2` with `FUNCTIONFS_HAS_FS_DESC | FUNCTIONFS_HAS_HS_DESC | FUNCTIONFS_HAS_SS_DESC` (adding `usb_ss_ep_comp_descriptor` per endpoint). On kernel ≥ 3.15 you can still safely keep the dedicated `usb_ep0_thread` and serialized IN/OUT threads.
6. **If the UDC does not assign `0x81/0x83/0x85/0x87`:** check `lsusb -d 045e:0719 -v`. Some UDCs (like `ci_hdrc` or `musb`) only have 6–8 endpoints or allocate endpoints in declaration order including both IN and OUT; adjust `NUM_INTERFACES` (e.g., 1 or 3 interfaces for 1–2 players) or inspect how the UDC names `epX` in `/sys/class/udc/`.

### D. Controllers & `evdev` Differences
- **MAC byte order:** Linux 3.4 `uhid` reverses `EVIOCGUNIQ` bytes (e.g. `FF:EE:DD:CC:BB:AA` for `AA:BB:CC:DD:EE:FF`). On newer kernels where `EVIOCGUNIQ` is already normal order, remove the reversal in `format_bt_mac()` (`x360w_bridge.c`) and `Models.reverseBtMac()` (`Models.java`).
- **Button remapping:** Run `getevent -lt /dev/input/eventX` or inspect **Last raw key** in the app's **Test Input** tab, then adjust `apply_key()` in `x360w_bridge.c` and `applyScanCode()` in `MainActivity.java`.
- **Axis mapping:** `x360w_bridge.c` auto-detects `has_rx_ry` (`ABS_RX`/`ABS_RY` vs `ABS_Z`/`ABS_RZ` + `ABS_BRAKE`/`ABS_GAS`). Verify min/max and neutral center on new controllers.
- **Optional rumble on newer kernels:** If `/dev/hidraw*` and `EV_FF` exist and the user wants force feedback, forward `00 01 0f c0 00 <big> <small>` in `usb_out_thread` to `FF_RUMBLE` (`EVIOCSFF`) — note you must keep `EVIOCGRAB` or open `ev_fd` `O_RDWR`.

### E. Power-Supply Paths, Auto-Boot & Home Launcher
- **Watchdog power paths:** Check `is_powered()` in `scripts/idle-watchdog.sh` against `/sys/class/power_supply/*/online` (some newer Qualcomm kernels use `usbin` or `dc`, and some Android 11+ `dumpsys power` formats differ slightly from `mLastUserActivityTime=<n> (<ms> ms ago)`).
- **Auto-boot on USB power:** Test `fastboot oem off-mode-charge 0` first (Qualcomm/Nexus/Pixel/Motorola). If unsupported, alternatives are vendor-specific (e.g. `fastboot oem enable-charger-screen false`, Magisk `overlay.d` setting `sys.boot_from_charger_mode=1` on `ro.bootmode=charger`, or Samsung `lpm` binary wrapper — always keep a verified `boot` backup and TWRP/fastboot recovery path).
- **Fallback launcher:** `kiosk-setup.sh` auto-detects and saves the stock Home component to `/data/local/x360w/fallback-home.conf`, which both `BridgeRepo.java` and `kiosk-restore.sh` read. Verify it works by tapping **Stock Launcher** in **Settings**.
- **Broken power button:** On LineageOS, enable `volume_wake_screen = 1` in `content://lineagesettings/system` after checking `/sys/devices/*gpio_keys*/power/wakeup` is `enabled`.

### F. Adding Another UI Language
Add `app/res/values-<code>/strings.xml` copied from `app/res/values/strings.xml`, and add the code to `LANG_OPTS`, `langRes`, and `attachBaseContext()` in `MainActivity.java`. Remember to pass `savedInstanceState` (already done) so `recreate()` stays on the **Settings** tab, and note `sessionAutoStartHandled` is `static` so `recreate()` will not re-toggle USB.

---

## 6. Verification Checklist (Before Finishing)

1. `sh -n scripts/*.sh` on host and `/system/bin/sh -n` on device (`mksh`).
2. `make build apk` completes with **zero warnings** (`-Wall -Wextra`, `-Xlint:deprecation -Xlint:unchecked`).
3. Run a **timed** USB switch (`--timeout 20 --verbose`) and verify:
   - Host `lsusb` shows `045e:0719`.
   - Host `lsusb -d 045e:0719 -v` confirms physical endpoints `0x81/0x01`, `0x83/0x03`, `0x85/0x05`, `0x87/0x07` on `ff/5d/81` interfaces.
   - Host `xpad` binds all 4 interfaces and creates `/dev/input/js*` for each connected controller.
   - `/proc/<pid>/task/*/wchan` confirms the **main thread** is in `poll_schedule_timeout` (not `ffs_ep0_read`).
   - `idle_sec` in `/data/local/tmp/x360w_status.txt` increments every second while idle.
   - `SIGHUP` + `/data/local/tmp/x360w_ping` logs `RELOAD` / `PING` and `TX presence ... OK` **before** `UNBIND`.
   - ADB restores cleanly after timeout.
4. If `/dev/uinput` is available, run a rapid press/release test + sub-LSB jitter test + abrupt detach/reconnect test (verify `last_btn=0`, `INIT` sticks centered at `0`, `drop > 0`, neutral release on detach, instant input on reconnect within 25 s, `eintr=0`, `err=0`).
5. After `adb install -r`, confirm zero crashes in `logcat -b crash`, verify the UI screenshot (if ADB stays up), and verify `idle-watchdog.sh` is running (`wl_active=` empty while powered).
6. Run a quick grep to confirm no device serials, MAC addresses, or personal package names leaked into tracked files.

---

## 7. Known Pitfalls We Already Hit (Save Yourself Time)

- **Linux 3.4 `f_fs.c` `ep0` has no `.poll()`:** Putting `ep0` in `poll()` blocks `main()` inside `read(ep0)` until `UNBIND`, freezing hot-plug, button presses, and `SIGHUP`. Always keep `ep0` in `usb_ep0_thread`.
- **Same low nibble for IN & OUT in FFS v1:** Using `0x81` and `0x01` in descriptors causes kernel 3.4 to fail with `-EINVAL` (`ffs failed`). Use distinct logical indices `1..14`.
- **Qualcomm 3.4 shared `completion` & 1024-byte OUT rounding:** Concurrent `write()` calls overwrite `ffs->epin_completion`; OUT reads round buffer length up to 1024 bytes. Keep serialized IN/OUT worker threads and a 1024-byte OUT buffer.
- **Stale `epfile->error = 1`:** Set on `set_alt()` during `SET_CONFIGURATION`, cleared only on `open()`. Always close/reopen `epX` after `ENABLE` and on `ENODEV`/`ESHUTDOWN`.
- **Deep sleep halting `idle-watchdog.sh`:** In ADB mode `x360w_bridge` is not running, so `sleep 5` freezes when the screen turns off. Keep the countdown-only `x360w_idle` wakelock (released via `trap` and `kiosk-restore.sh`).
- **32-bit `mksh` overflow & `pkill -f`:** Avoid `date +%s%N` in device scripts (use `/proc/uptime` + `awk`), and never run `pkill -f foo` inside `su -c "... foo ..."` (it kills its own shell).
- **Default `HidSSRMaxLatency = 65535`:** Causes 500 ms BT sniff-subrating lag on Android 8.1 after 30 s. Patch to `0` while BT is stopped.
- **Repeated `open()`/`close()` of `/dev/input/event0` (`qpnp_pon`):** On Nexus 5 Linux 3.4, `close("/dev/input/event0")` blocks for **29 ms avg / 110 ms max** (RCU grace period / driver release). Polling `/dev/input` every 250 ms froze `main()` invisibly to `tx_max`/`q_max`. Keep `inotify` + the `(name, ino, rdev)` non-gamepad skip cache so `event0..N` are probed once at startup.
- **`setpriority()` and ext4 status writes:** Call `setpriority(PRIO_PROCESS, 0, -15)` *before* `pthread_create()` (and inside worker threads) so `usb_in_thread` does not stay at `nice 0`. Keep the atomic status file on `tmpfs` (`/dev/.x360w_status.txt`, symlinked at `/data/local/tmp/x360w_status.txt`) to avoid ~1 ms+ ext4 writes/journal stalls on the input loop.
