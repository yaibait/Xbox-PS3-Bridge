#!/system/bin/sh
# Auto-shutdown watchdog for Nexus 5 PS3 Bridge appliance.
# Runs every 5s. Reads AUTO_SHUTDOWN_MIN from /data/local/x360w/config.conf (default 10; 0=off).
#
# While USB/AC/wireless 5V power is present (e.g. PS3 is ON or plugged into PC),
# the timer stays paused to avoid an instant shutdown->reboot loop when off-mode-charge=0.
# Once power is cut (PS3 turned OFF / unplugged), if there is neither controller input
# nor screen/button activity for AUTO_SHUTDOWN_MIN minutes, Nexus 5 shuts down cleanly.

DIR=/data/local/x360w
CFG="$DIR/config.conf"
PIDFILE=/data/local/tmp/x360w_watchdog.pid
STATUS=/data/local/tmp/x360w_status.txt
IDLE_OUT=/data/local/tmp/x360w_idle.txt
IDLE_TMP=/data/local/tmp/x360w_idle.txt.tmp
LOG=/data/local/tmp/x360w_bridge.log
BPID=/data/local/tmp/x360w_bridge.pid
WL_NAME=x360w_idle
wl_held=0

wl_acquire() {
  if [ "$wl_held" -eq 0 ]; then
    printf "%s" "$WL_NAME" > /sys/power/wake_lock 2>/dev/null || true
    wl_held=1
  fi
}

wl_release() {
  if [ "$wl_held" -eq 1 ]; then
    printf "%s" "$WL_NAME" > /sys/power/wake_unlock 2>/dev/null || true
    wl_held=0
  fi
}

trap 'wl_release; exit 0' TERM INT HUP EXIT

if [ -f "$PIDFILE" ]; then
  old=$(cat "$PIDFILE" 2>/dev/null)
  [ -n "$old" ] && [ "$old" != "$$" ] && kill "$old" 2>/dev/null
fi
echo "$$" > "$PIDFILE"

is_powered() {
  [ "$(cat /sys/class/power_supply/usb/online 2>/dev/null)" = "1" ] && return 0
  [ "$(cat /sys/class/power_supply/ac/online 2>/dev/null)" = "1" ] && return 0
  [ "$(cat /sys/class/power_supply/wireless/online 2>/dev/null)" = "1" ] && return 0
  return 1
}

uptime_sec() {
  awk '{printf "%d", $1}' /proc/uptime 2>/dev/null
}

last_state=""
write_state() {
  cur_state="$1:$2:$3"
  [ "$cur_state" = "$last_state" ] && [ -f "$IDLE_OUT" ] && return 0
  printf "state=%s\nremaining=%s\nlimit=%s\n" "$1" "$2" "$3" > "$IDLE_TMP" 2>/dev/null
  chmod 0644 "$IDLE_TMP" 2>/dev/null
  mv -f "$IDLE_TMP" "$IDLE_OUT" 2>/dev/null
  last_state="$cur_state"
}

last_active=$(uptime_sec)
[ -z "$last_active" ] && last_active=0

while true; do
  AUTO_SHUTDOWN_MIN=10
  [ -f "$CFG" ] && . "$CFG" 2>/dev/null || true
  case "$AUTO_SHUTDOWN_MIN" in
    ''|*[!0-9]*) AUTO_SHUTDOWN_MIN=10 ;;
  esac

  now=$(uptime_sec)
  [ -z "$now" ] && now=0
  limit=$((AUTO_SHUTDOWN_MIN * 60))

  if [ "$AUTO_SHUTDOWN_MIN" -le 0 ]; then
    wl_release
    last_active=$now
    write_state DISABLED -1 0
  elif is_powered; then
    wl_release
    last_active=$now
    write_state POWERED -1 "$limit"
  else
    # Keep CPU awake (screen still turns off) so sleep 5 finishes on time even in ADB mode
    wl_acquire
    # 1) Controller activity from x360w_bridge status file
    if [ -r "$STATUS" ]; then
      pad_idle=$(sed -n 's/^idle_sec=\([0-9]*\).*/\1/p' "$STATUS" 2>/dev/null | head -n 1)
      if [ -n "$pad_idle" ] && [ "$pad_idle" -lt 6 ]; then
        last_active=$now
      fi
    fi

    # 2) Touchscreen / phone button activity from PowerManager
    ms_ago=$(dumpsys power 2>/dev/null | sed -n 's/.*mLastUserActivityTime=[0-9]* (\([0-9]*\) ms ago).*/\1/p' | head -n 1)
    if [ -n "$ms_ago" ] && [ "$ms_ago" -lt 6000 ]; then
      last_active=$now
    fi

    elapsed=$((now - last_active))
    [ "$elapsed" -lt 0 ] && elapsed=0
    rem=$((limit - elapsed))

    if [ "$rem" -le 0 ]; then
      # Re-verify power is still absent right before shutdown
      if ! is_powered; then
        echo "=== AUTO-SHUTDOWN after ${AUTO_SHUTDOWN_MIN}m idle (unplugged) $(date) ===" >> "$LOG"
        write_state SHUTTING_DOWN 0 "$limit"
        if [ -f "$BPID" ]; then
          kill "$(cat "$BPID")" 2>/dev/null
        fi
        printf "x360w_bridge" > /sys/power/wake_unlock 2>/dev/null || true
        wl_release
        sync
        svc power shutdown 2>/dev/null || setprop sys.powerctl shutdown 2>/dev/null
        sleep 6
        reboot -p 2>/dev/null
        exit 0
      else
        last_active=$now
        write_state POWERED -1 "$limit"
      fi
    else
      write_state COUNTDOWN "$rem" "$limit"
    fi
  fi

  sleep 5
done
