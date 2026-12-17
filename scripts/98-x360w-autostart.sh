#!/system/bin/sh
# Magisk service.d hook for Xbox PS3 Bridge appliance:
#   - Always launches idle-watchdog.sh (sleeps harmlessly if AUTO_SHUTDOWN_MIN=0)
#   - Automatically starts PS3 USB mode (045e:0719) if /data/local/x360w/autostart exists
DIR=/data/local/x360w
[ -d "$DIR" ] || exit 0
(
  i=0
  while [ "$(getprop sys.boot_completed)" != "1" ] && [ $i -lt 60 ]; do
    sleep 1
    i=$((i + 1))
  done
  sleep 6
  if [ -x "$DIR/idle-watchdog.sh" ]; then
    setsid /system/bin/sh "$DIR/idle-watchdog.sh" </dev/null >/dev/null 2>&1 &
  fi
  if [ -f "$DIR/autostart" ] && [ -x "$DIR/x360w-mode.sh" ]; then
    P=$(cat /data/local/tmp/x360w_bridge.pid 2>/dev/null)
    if [ -z "$P" ] || ! kill -0 "$P" 2>/dev/null; then
      if ! ps -Af 2>/dev/null | grep -q '[x]360w-mode.sh'; then
        setsid /system/bin/sh "$DIR/x360w-mode.sh" </dev/null >/dev/null 2>&1 &
      fi
    fi
  fi
) &
