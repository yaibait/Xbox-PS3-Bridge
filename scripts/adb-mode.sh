#!/system/bin/sh
# Stop x360w_bridge and restore Nexus 5 USB to normal ADB mode (18d1:4ee7).
# Usage (as root): sh /data/local/x360w/adb-mode.sh

DIR=/data/local/x360w
LOG=/data/local/tmp/x360w_bridge.log
PIDFILE=/data/local/tmp/x360w_bridge.pid
[ -f "$DIR/device.conf" ] && . "$DIR/device.conf" 2>/dev/null || true
USB="${USB_DIR:-/sys/class/android_usb/android0}"
VID="${ADB_VID:-18d1}"
PID="${ADB_PID:-4ee7}"
MANUF="${ADB_MANUF:-LGE}"
PROD="${ADB_PROD:-Nexus 5}"

echo "=== adb-mode restore $(date) ===" >> "$LOG"

# Disable USB gadget first so any blocking FunctionFS endpoint I/O unblocks cleanly
echo 0 > "$USB/enable"

if [ -f "$PIDFILE" ]; then
  kill "$(cat "$PIDFILE")" 2>/dev/null
  sleep 0.5
  kill -9 "$(cat "$PIDFILE")" 2>/dev/null
  rm -f "$PIDFILE"
fi
pkill -f x360w_bridge 2>/dev/null || true
rm -f /data/local/tmp/x360w_status.txt /data/local/tmp/x360w_status.txt.tmp /dev/.x360w_status.txt /dev/.x360w_status.txt.tmp /data/local/tmp/x360w_ping
printf "x360w_bridge" > /sys/power/wake_unlock 2>/dev/null || true
sleep 0.2

echo "$VID" > "$USB/idVendor"
echo "$PID" > "$USB/idProduct"
echo 0 > "$USB/bDeviceClass"
echo 0 > "$USB/bDeviceSubClass"
echo 0 > "$USB/bDeviceProtocol"
printf "%s" "$MANUF" > "$USB/iManufacturer" 2>/dev/null || true
printf "%s" "$PROD" > "$USB/iProduct" 2>/dev/null || true
echo adb > "$USB/functions"
echo 1 > "$USB/enable"
start adbd
echo "ADB restored" >> "$LOG"
