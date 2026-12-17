#!/system/bin/sh
# Revert Xbox PS3 Bridge appliance mode back to a normal Android device.
# Run as root: su -c sh /data/adb/x360w-kiosk-restore.sh

DIR=/data/local/x360w
DISABLED_LOG="$DIR/disabled-pkgs.txt"
FALLBACK_FILE="$DIR/fallback-home.conf"

if [ -f "$DISABLED_LOG" ]; then
  while IFS= read -r p; do
    p=$(echo "$p" | tr -d '\r')
    [ -n "$p" ] && pm enable "$p" 2>/dev/null || true
  done < "$DISABLED_LOG"
else
  # Fallback list if disabled-pkgs.txt is absent
  for p in org.lineageos.snap com.android.gallery3d org.lineageos.eleven \
           org.lineageos.audiofx org.lineageos.jelly org.lineageos.recorder \
           org.lineageos.lockclock org.lineageos.weather.provider com.android.calculator2 \
           com.android.calendar com.android.deskclock com.android.contacts \
           com.android.dialer com.android.messaging com.android.htmlviewer \
           com.svox.pico com.android.wallpaperpicker com.android.wallpaperbackup \
           com.android.backupconfirm com.android.sharedstoragebackup com.android.calllogbackup \
           com.android.managedprovisioning com.android.cellbroadcastreceiver com.android.stk \
           com.android.emergency com.android.development com.android.statementservice \
           com.android.providers.userdictionary com.android.providers.calendar \
           com.android.providers.blockednumber org.lineageos.profiles org.lineageos.setupwizard \
           com.android.camera2 com.android.email com.android.music com.android.browser; do
    pm enable "$p" 2>/dev/null || true
  done
fi

rm -f "$DIR/autostart" /data/adb/service.d/98-x360w-autostart.sh
if [ -f /data/local/tmp/x360w_watchdog.pid ]; then
  old=$(cat /data/local/tmp/x360w_watchdog.pid 2>/dev/null)
  [ -n "$old" ] && kill "$old" 2>/dev/null
  rm -f /data/local/tmp/x360w_watchdog.pid /data/local/tmp/x360w_idle.txt
fi
printf "x360w_idle" > /sys/power/wake_unlock 2>/dev/null || true

if [ -x "$DIR/adb-mode.sh" ]; then
  sh "$DIR/adb-mode.sh"
fi

FALLBACK_HOME=$(cat "$FALLBACK_FILE" 2>/dev/null | tr -d '\r')
[ -z "$FALLBACK_HOME" ] && FALLBACK_HOME="org.lineageos.trebuchet/com.android.launcher3.searchlauncher.SearchLauncher"
cmd package set-home-activity "$FALLBACK_HOME" 2>/dev/null || true
locksettings set-disabled false 2>/dev/null || true
svc wifi enable 2>/dev/null || true
echo "Restored recorded apps, launcher ($FALLBACK_HOME), Wi-Fi, and ADB mode."
echo "To re-enable offline charging screen, run in fastboot: fastboot oem off-mode-charge 1"
