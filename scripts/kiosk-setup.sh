#!/system/bin/sh
# Configure a rooted Android device as a dedicated Xbox PS3 Bridge appliance (reversible).
# Tested on Google Nexus 5 (hammerhead, LineageOS 15.1). Uses `pm disable-user --user 0`
# so app data is preserved and /system is never modified.
#
# Usage (as root):
#   su -c sh /data/local/x360w/kiosk-setup.sh
#   EXTRA_KEEP_PKGS="com.example.foo" su -c sh /data/local/x360w/kiosk-setup.sh
#
# Revert via:
#   su -c sh /data/local/x360w/kiosk-restore.sh   (or /data/adb/x360w-kiosk-restore.sh)

DIR=/data/local/x360w
DISABLED_LOG="$DIR/disabled-pkgs.txt"
FALLBACK_FILE="$DIR/fallback-home.conf"
APP_PKG="dev.binh.xboxps3bridge"
KEEP_3P="com.topjohnwu.magisk $APP_PKG ${EXTRA_KEEP_PKGS:-}"

mkdir -p "$DIR"

# Record current stock Home launcher before switching (if not already our app)
if [ ! -f "$FALLBACK_FILE" ]; then
  cur_home=$(cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME 2>/dev/null | tail -n 1)
  case "$cur_home" in
    *"$APP_PKG"*|""|*"No activity"*)
      cur_home=$(cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.HOME 2>/dev/null \
        | grep '/' | grep -v "$APP_PKG" | grep -v 'FallbackHome' | head -n 1 | tr -d ' \r')
      ;;
  esac
  [ -n "$cur_home" ] && echo "$cur_home" > "$FALLBACK_FILE"
fi
FALLBACK_PKG=$(cut -d'/' -f1 "$FALLBACK_FILE" 2>/dev/null)

# Common AOSP / LineageOS non-essential system packages.
# Keeps: Settings, Bluetooth, PrintSpooler/bips/printservice.recommendation (avoids
# Settings -> Connected devices ANR on LineageOS 15.1), SystemUI, fallback launcher,
# keyboard, PackageInstaller, WebView, Phone/Telecom/core providers, Magisk.
PKGS_SYS="
org.lineageos.snap com.android.gallery3d org.lineageos.eleven
org.lineageos.audiofx org.lineageos.jelly org.lineageos.recorder
org.lineageos.lockclock org.lineageos.weather.provider com.android.calculator2
com.android.calendar com.android.deskclock com.android.contacts
com.android.dialer com.android.messaging com.android.htmlviewer
com.svox.pico com.android.wallpaperpicker com.android.wallpaperbackup
com.android.backupconfirm com.android.sharedstoragebackup com.android.calllogbackup
com.android.managedprovisioning com.android.cellbroadcastreceiver com.android.stk
com.android.emergency com.android.development com.android.statementservice
com.android.providers.userdictionary com.android.providers.calendar
com.android.providers.blockednumber org.lineageos.profiles org.lineageos.setupwizard
com.android.camera2 com.android.email com.android.music com.android.browser
"

is_in_list() {
  needle="$1"
  shift
  for item in "$@"; do
    [ "$item" = "$needle" ] && return 0
  done
  return 1
}

disable_and_record() {
  pkg="$1"
  [ -z "$pkg" ] && return
  [ "$pkg" = "$FALLBACK_PKG" ] && return
  if pm disable-user --user 0 "$pkg" >/dev/null 2>&1; then
    if ! grep -qx "$pkg" "$DISABLED_LOG" 2>/dev/null; then
      echo "$pkg" >> "$DISABLED_LOG"
    fi
    echo "disabled: $pkg"
  fi
}

echo "=== Disabling third-party apps (data kept, reversible) ==="
for line in $(pm list packages -e -3 2>/dev/null); do
  p="${line#package:}"
  p=$(echo "$p" | tr -d '\r')
  if is_in_list "$p" $KEEP_3P; then
    echo "keep: $p"
  else
    disable_and_record "$p"
  fi
done

echo "=== Disabling non-essential AOSP/LineageOS system apps ==="
for p in $PKGS_SYS; do
  disable_and_record "$p"
done

echo "=== Ensuring critical packages remain enabled ==="
for p in com.android.settings com.android.bluetooth com.android.bluetoothmidiservice \
         com.android.printspooler com.android.bips com.android.printservice.recommendation \
         com.topjohnwu.magisk "$APP_PKG" com.android.webview "$FALLBACK_PKG"; do
  [ -n "$p" ] && pm enable "$p" >/dev/null 2>&1 || true
done

echo "=== Setting Xbox PS3 Bridge as default Home & disabling lockscreen ==="
cmd package set-home-activity "$APP_PKG/.MainActivity"
locksettings set-disabled true 2>/dev/null || true

echo "=== Configuring 10-min auto-shutdown & Magisk boot hook ==="
if [ ! -f "$DIR/config.conf" ]; then
  printf "DEADZONE=2500\nGRAB=1\nVERBOSE=0\nAUTO_SHUTDOWN_MIN=10\n" > "$DIR/config.conf"
elif ! grep -q "^AUTO_SHUTDOWN_MIN=" "$DIR/config.conf"; then
  echo "AUTO_SHUTDOWN_MIN=10" >> "$DIR/config.conf"
fi

if [ -f "$DIR/98-x360w-autostart.sh" ] && [ -d /data/adb/service.d ]; then
  cp -f "$DIR/98-x360w-autostart.sh" /data/adb/service.d/98-x360w-autostart.sh
  chmod 0755 /data/adb/service.d/98-x360w-autostart.sh
fi
if [ -f "$DIR/kiosk-restore.sh" ] && [ -d /data/adb ]; then
  cp -f "$DIR/kiosk-restore.sh" /data/adb/x360w-kiosk-restore.sh
  chmod 0755 /data/adb/x360w-kiosk-restore.sh
fi

if [ -x "$DIR/idle-watchdog.sh" ]; then
  setsid /system/bin/sh "$DIR/idle-watchdog.sh" </dev/null >/dev/null 2>&1 &
fi

# Whitelist bridge & Bluetooth from Doze; keep BT on, NFC & Wi-Fi off (reduces 2.4 GHz contention)
dumpsys deviceidle whitelist +"$APP_PKG" >/dev/null 2>&1 || true
dumpsys deviceidle whitelist +com.android.bluetooth >/dev/null 2>&1 || true
svc bluetooth enable 2>/dev/null || true
svc nfc disable 2>/dev/null || true
svc wifi disable 2>/dev/null || true

echo "=== KIOSK SETUP DONE ==="
echo "Recorded disabled packages in $DISABLED_LOG"
echo "Fallback launcher: $(cat "$FALLBACK_FILE" 2>/dev/null || echo unknown)"
