#!/system/bin/sh
# Switch Nexus 5 USB into Xbox 360 Wireless Receiver (045e:0719) bridge mode.
# Usage (as root):
#   sh /data/local/x360w/x360w-mode.sh                  # stay in PS3 mode until reboot or adb-mode.sh
#   sh /data/local/x360w/x360w-mode.sh --timeout 30     # auto-restore ADB after 30s (safe testing)
#   sh /data/local/x360w/x360w-mode.sh --verbose        # verbose event log

DIR=/data/local/x360w
LOG=/data/local/tmp/x360w_bridge.log
PIDFILE=/data/local/tmp/x360w_bridge.pid
[ -f "$DIR/device.conf" ] && . "$DIR/device.conf" 2>/dev/null || true
USB="${USB_DIR:-/sys/class/android_usb/android0}"
FFS="${FFS_DIR:-/dev/usb-ffs/adb}"

TIMEOUT=0
EXTRA=""
if [ -f "$DIR/config.conf" ]; then
  . "$DIR/config.conf" 2>/dev/null || true
  [ "${GRAB:-1}" = "0" ] && EXTRA="$EXTRA --no-grab"
  [ "${VERBOSE:-0}" = "1" ] && EXTRA="$EXTRA --verbose"
  [ -n "${DEADZONE:-}" ] && EXTRA="$EXTRA --deadzone $DEADZONE"
fi
while [ $# -gt 0 ]; do
  case "$1" in
    --timeout) TIMEOUT="$2"; shift 2 ;;
    --verbose|-v|--no-grab) EXTRA="$EXTRA $1"; shift ;;
    --deadzone) EXTRA="$EXTRA --deadzone $2"; shift 2 ;;
    *) shift ;;
  esac
done

[ -s "$LOG" ] && cp -f "$LOG" /data/local/tmp/x360w_bridge.prev.log 2>/dev/null || true
echo "=== x360w-mode start $(date) ===" > "$LOG"

# Stop previous instance if any
if [ -f "$PIDFILE" ]; then
  kill "$(cat "$PIDFILE")" 2>/dev/null
  sleep 0.5
  kill -9 "$(cat "$PIDFILE")" 2>/dev/null
  rm -f "$PIDFILE"
fi
pkill -f x360w_bridge 2>/dev/null || true

# Stop adbd so /dev/usb-ffs/adb/ep0 is released
stop adbd
sleep 1
echo 0 > "$USB/enable"

# Launch bridge daemon (writes FunctionFS descriptors before enabling USB)
"$DIR/x360w_bridge" --ffs-dir "$FFS" $EXTRA >> "$LOG" 2>&1 &
DPID=$!
echo "$DPID" > "$PIDFILE"

# Wait up to 3s for ep14 to appear (confirms descriptors accepted)
i=0
while [ ! -e "$FFS/ep14" ] && [ $i -lt 30 ]; do
  sleep 0.1
  i=$((i + 1))
done

if [ ! -e "$FFS/ep14" ]; then
  echo "ERROR: ep14 not created, restoring ADB" >> "$LOG"
  exec sh "$DIR/adb-mode.sh"
fi

echo 045e > "$USB/idVendor"
echo 0719 > "$USB/idProduct"
echo 0100 > "$USB/bcdDevice" 2>/dev/null || true
echo 255 > "$USB/bDeviceClass"
echo 255 > "$USB/bDeviceSubClass"
echo 255 > "$USB/bDeviceProtocol"
printf "Microsoft" > "$USB/iManufacturer" 2>/dev/null || true
printf "Xbox 360 Wireless Receiver" > "$USB/iProduct" 2>/dev/null || true
echo adb > "$USB/functions"
echo 1 > "$USB/enable"

echo "USB enabled: $(cat "$USB/idVendor"):$(cat "$USB/idProduct") state=$(cat "$USB/state")" >> "$LOG"

if [ "$TIMEOUT" -gt 0 ] 2>/dev/null; then
  echo "Auto-restore ADB in ${TIMEOUT}s" >> "$LOG"
  sleep "$TIMEOUT"
  exec sh "$DIR/adb-mode.sh"
fi
