# Cầu nối Android → PS3 CFW cho nhiều tay Xbox (`x360w_bridge`)

🇬🇧 **[English](README.md)** · 🤖 **[Hướng dẫn cho AI Agent](AGENTS.md)**

Biến một chiếc điện thoại Android đã root (không cần build lại kernel hay flash ROM tùy biến) thành bộ nhận **tối đa 4 tay cầm Xbox qua Bluetooth → xuất sang PS3 CFW qua 1 cáp USB duy nhất** (dùng với `PS3xPAD`), hoặc cắm máy tính Linux (`xpad`).

```text
  Tối đa 4 tay Xbox Bluetooth (045e:02fd, v.v.)
                 │  Bluetooth Classic HID (/dev/input/event*)
                 ▼
  ┌──────────────────────────────────────────────┐
  │ Android đã root (tham chiếu: Nexus 5 /       │
  │ LineageOS 15.1, kernel 3.4 gốc, Magisk 30.6) │
  │  • x360w_bridge (daemon C, FunctionFS v1)    │
  │  • App Xbox PS3 Bridge (EN / VI, hỗ trợ đặt  │
  │    làm màn hình chính Home)                  │
  └──────────────────────────────────────────────┘
                 │  1 cáp USB duy nhất
                 │  Giả lập Xbox 360 Wireless Receiver (045e:0719)
                 ▼
  PS3 CFW (Cobra + PS3xPAD v0.8)  hoặc  Linux PC (xpad)
```

> **Muốn tùy biến sang điện thoại Android khác?** Hãy đưa cho AI coding agent đọc tệp **[AGENTS.md](AGENTS.md)** — tệp này chứa đầy đủ quy trình khảo sát thiết bị, hướng dẫn port từ `android_usb` sang `ConfigFS`, các lỗi đặc thù của `FunctionFS`, giao thức `PS3xPAD` và checklist kiểm thử.

---

## Tính năng chính

- **1 cáp USB cho tối đa 4 tay (`045e:0719`):** Giả lập đầu thu Xbox 360 Wireless Receiver bằng `FunctionFS` v1 (không cần `f_hid` hay `libcomposite`). Khai báo 7 interface (4 interface thật `ff/5d/81` xen kẽ 3 interface giả `ff/5d/82`) với chỉ số endpoint logic `1..14` để `dwc3` cấp đúng 4 cặp endpoint vật lý lẻ `0x81/0x01`, `0x83/0x03`, `0x85/0x05`, `0x87/0x07` mà `PS3xPAD` yêu cầu.
- **Chạy thẳng trên kernel 3.4 gốc của Nexus 5:** Đã xử lý toàn bộ đặc thù của `f_fs.c` và `dwc3` trên Qualcomm MSM8974 kernel 3.4 (tách `ep0` sang thread riêng vì `ep0` 3.4 không có `.poll()`, tuần tự hóa ghi IN & chia lát đọc OUT 1024 byte do dùng chung `completion`, mở lại `epX` khi `ENABLE`/`ENODEV`, chừa khoảng cách chống race `DWC3_EP_BUSY`).
- **Tối ưu độ trễ cho `PS3xPAD`:**
  - Chạy ở mức ưu tiên `nice -10`.
  - **Lọc nhiễu analog 8-bit:** `PS3xPAD` chỉ dùng byte cao của mỗi trục cần 16-bit; daemon tự bỏ các gói nhích dưới 1 bước 8-bit và rung ranh giới `1 LSB` (`abs(delta) < 256` với cần, `< 2` với cò `LT/RT`), nhưng luôn giữ chính xác mốc về tâm `0` và kịch biên.
  - **Ưu tiên nút bấm khỏi nhịp analog:** Thay đổi nút/D-Pad gửi ngay (`8 ms`, sàn `2 ms`), không bị kẹt sau nhịp chờ analog (`16 ms`, ~62,5 Hz) — tránh nhồi đầy hàng đợi FIFO 10 gói của `PS3xPAD`.
  - **Tự gửi lại khi lỗi & đồng bộ `SYN_DROPPED`:** Nếu ghi USB gặp timeout/lỗi, gói mới nhất (kể cả gói nhả nút) được giữ lại để gửi lại, tự mở lại endpoint sau 3 lỗi liên tiếp, và tự đọc lại `EVIOCGKEY`/`EVIOCGABS` khi gặp `SYN_DROPPED`.
- **Hot-plug & nối lại mượt mà:**
  - Quét `/dev/input/event*` mỗi `250 ms`, giữ cố định slot Player 1–4 theo MAC (`slots.conf`).
  - **Giữ slot USB ảo 25 giây khi rớt BT:** Khi tay đột ngột mất kết nối, app báo ngắt ngay và daemon gửi ngay gói trung tính (nhả hết nút/cần về `0`), nhưng trì hoãn gửi `08 00` trong 25 giây để PS3 không hủy tay ảo nếu tay nối lại sớm. *(Đổi slot `▲▼`, rút cáp USB, dừng daemon hoặc bấm **Ping PS3** sẽ xả `08 00` ngay.)*
  - Thử gửi lại gói `08 80` tối đa 5 lần (`0; 0,5; 1,5; 2,5; 3,5 giây`) cho tới khi host trả gói LED (`00 00 08 4x`), kèm nhịp chờ `20 ms` cho `PS3xPAD` đăng ký tay ảo.
  - Bỏ qua giá trị `0/65535` chưa khởi tạo của thiết bị `uhid` mới `ATTACH` để cần không bị lệch kịch góc `-32768`.
  - Mặc định bật `EVIOCGRAB` để tay cầm không bấm nhầm giao diện Android khi chơi.
- **Ứng dụng Android `Xbox PS3 Bridge` (~141 KB, thuần SDK, không cần Gradle/AndroidX):**
  - **Hỗ trợ song ngữ Anh (mặc định) & Tiếng Việt**, có nút chuyển ngay trong **Cài đặt** (`Tự động / English / Tiếng Việt`).
  - **Mặc định tự bật chế độ PS3 khi mở app** (bấm **VỀ CHẾ ĐỘ ADB (TẮT PS3)** để tắt tạm trong phiên, hoặc tắt hẳn trong **Cài đặt**).
  - Hiển thị 4 thẻ P1–P4 (MAC thật, VID:PID, `eventX`, nhãn LED, đặt tên gợi nhớ, đổi thứ tự `▲`/`▼` qua `SIGHUP`).
  - Tab **Test nút** vẽ trực tiếp 20 Hz (2 cần + vòng deadzone, LT/RT, LB/RB, D-Pad, A/B/X/Y kèm ký hiệu `× ○ □ △`, Start/Select/PS, và **Mã phím raw cuối**; có chế độ test qua sự kiện Android khi ở ADB).
  - Thanh trượt deadzone (`0–8000`), công tắc `EVIOCGRAB`, `verbose`, tự bật PS3 sớm qua Magisk `service.d`, hẹn giờ tự tắt máy (`Tắt / 1p / 5p / 10p / 15p / 30p`), nút lối thoát hệ thống (`Cài đặt gốc`, `Magisk`, `Launcher gốc`, `Home: App này`, `Khởi động lại`, `Tắt máy`), **Cài lại binary**, hướng dẫn PS3 và xem log daemon.
  - Dùng 1 shell `su` duy nhất (`SuShell.java`) để chạy ổn định dưới `SELinux Enforcing`.
- **Chế độ máy chuyên dụng tùy chọn (hoàn tác được):** tự bật khi PS3 cấp 5V USB (`off-mode-charge 0`), tự tắt khi mất 5V USB và không tương tác (`idle-watchdog.sh`), đặt app làm Home mặc định và tạm tắt app thừa bằng `pm disable-user --user 0` (giữ nguyên dữ liệu).

---

## Biên dịch & cài đặt

Cần máy tính Linux/macOS có **Android SDK** (`build-tools`, `platforms/android-*`), **Android NDK**, **JDK 11+** (`javac`, `keytool`), **Python 3** và **`adb`** (kèm `fastboot` nếu bật `off-mode-charge`).

`Makefile` tự dò bản NDK, `build-tools`, `android.jar` mới nhất dưới `~/Android/Sdk`. Bạn có thể ghi đè qua tham số lệnh hoặc tạo tệp `local.mk` (đã nằm trong `.gitignore`):

```makefile
# Ví dụ local.mk (không bị commit lên git)
ADB := adb -s SERIAL_THIET_BI_CUA_BAN
```

```bash
make check     # kiểm tra đường dẫn SDK, NDK, compiler, javac
make build     # biên dịch x360w_bridge
make apk       # đóng gói & ký xbox-ps3-bridge.apk (nhúng sẵn binary + scripts)
make push      # đẩy daemon & scripts vào /data/local/x360w/
make install   # chạy push + apk + adb install -r
```

---

## Cách thiết lập nhanh

### 1. Trên PS3 CFW (làm 1 lần)

1. Tải **`PS3xPAD` v0.8** (`aldostools/PS3xPAD`), chép `plugins/ps3xpad/` vào `/dev_hdd0/plugins/ps3xpad/`.
2. Thêm vào `/dev_hdd0/boot_plugins.txt` (cần bật Cobra):
   ```text
   /dev_hdd0/plugins/ps3xpad/xpad_vsh.sprx
   ```
3. **Rất nên chỉnh để giảm trễ** — mở `/dev_hdd0/plugins/ps3xpad/xpad_settings.txt`:
   ```ini
   RUMBLE = 0
   RESPONSE_TIME = 2
   ```
   *(Mặc định `10` dễ làm đầy hàng đợi FIFO 10 gói của `PS3xPAD` khi game nặng; cũng có thể giảm nhanh bằng `START + SELECT + L1` và lưu bằng `START + SELECT + ○`. Nếu game nặng hơi khựng FPS ở `1–2`, tăng lên `3–4`.)*
4. Khởi động lại PS3 (sẽ hiện thông báo `XPAD Loaded`).
5. *(Tùy chọn cho tay Xbox One đời đầu không có Bluetooth)*: cắm cáp micro-USB thẳng vào **cổng USB thứ 2** của PS3 (`045e:02d1` có sẵn; nếu `045e:02dd`, thêm `0x045e,0x02dd,Microsoft X-Box One pad,XTYPE_XBOXONE` vào `xpad_devices.txt`).

### 2. Trên Android

1. Chạy `make install` khi đang bật USB debugging.
2. Mở app **Xbox PS3 Bridge** và bấm **Grant** (cấp quyền Root trong Magisk, 1 lần).
3. Bấm **+ Ghép tay** để ghép tay Xbox (tối đa 4 tay). Dùng `▲` / `▼` đổi thứ tự P1–P4.
4. App **tự bật chế độ PS3 ngay khi mở** — chỉ cần cắm cáp USB vào PS3 để chơi.
5. Muốn quay lại ADB hoặc dùng việc khác: bấm **VỀ CHẾ ĐỘ ADB (TẮT PS3)** (tắt tạm trong phiên đó), hoặc vào **Cài đặt** tắt **Tự bật PS3 khi mở ứng dụng**.

---

## Tối ưu độ trễ Bluetooth & chế độ máy chuyên dụng

### Tối ưu Bluetooth (khuyên dùng khi chơi ≥ 2 tay)

Tắt Wi-Fi (tránh quét 2,4 GHz chung chip với Bluetooth) và tắt Sniff Subrating mặc định 500 ms (`HidSSRMaxLatency = 65535 → 0`) trên Android 8.1 *(phải tắt Bluetooth trước khi sửa `bt_config.conf`)*:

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

### Chế độ máy chuyên dụng (tự bật / tự tắt / ẩn app thừa)

- **Sao lưu `boot` trước khi chỉnh bootloader** (xem lệnh trong [README.md](README.md#b-dedicated-appliance-mode-home-launcher--auto-shutdown--debloat)).
- **Tự khởi động khi PS3 cấp 5V USB** (Nexus 5 / Qualcomm):
  ```bash
  adb reboot bootloader
  fastboot oem off-mode-charge 0
  fastboot reboot
  ```
- **Đặt làm Home, tạm tắt app thừa (giữ dữ liệu), bật watchdog 10 phút:**
  ```bash
  adb push scripts/kiosk-setup.sh /data/local/tmp/
  adb push scripts/kiosk-restore.sh /data/local/tmp/
  adb shell 'su -c "mv -f /data/local/tmp/kiosk-*.sh /data/local/x360w/ && chmod 0755 /data/local/x360w/kiosk-*.sh && sh /data/local/x360w/kiosk-setup.sh"'
  ```
- **Hoàn tác toàn bộ:**
  ```bash
  adb shell 'su -c "sh /data/adb/x360w-kiosk-restore.sh"'
  # Bật lại màn hình sạc offline (tùy chọn): fastboot oem off-mode-charge 1
  ```
- *(Mẹo cho máy hỏng nút nguồn trên LineageOS)*: bật sáng màn bằng phím âm lượng với `content insert --uri content://lineagesettings/system --bind name:s:volume_wake_screen --bind value:i:1`.

---

## Kiểm tra nhanh & đọc log chẩn đoán

```bash
# Test 30 giây từ máy tính rồi tự trả lại ADB
adb shell 'su -c "setsid /system/bin/sh /data/local/x360w/x360w-mode.sh --timeout 30 --verbose </dev/null >/dev/null 2>&1 &"'
```

Log nằm tại `/data/local/tmp/x360w_bridge.log` (phiên trước được lưu ở `/data/local/tmp/x360w_bridge.prev.log`). Khi dừng, daemon in thống kê từng slot:
- `ev`: tổng số `SYN_REPORT` đọc từ `evdev`; `drop`: số gói nhiễu analog dưới 1 bước 8-bit đã lọc bỏ.
- `burst`: số lần `≥ 4` `SYN_REPORT` dồn trong 1 lần `read()` (tăng cao = nhiễu/truyền lại Bluetooth).
- `tx_ok` / `btn`: số gói USB IN gửi thành công / gói ưu tiên nút bấm.
- `q_max`: độ trễ chờ tối đa trong `x360w_bridge` trước khi `write()`.
- `avg` / `max` / `gt20`: độ trễ ghi USB và số gói `≥ 20 ms`; `eintr` / `err`: số lần timeout / lỗi I/O.

## Giới hạn đã biết

- **Không có rung (Force Feedback):** Kernel 3.4 `hid-generic` không có `EV_FF` và `/dev/hidraw*`.
- **Không hỗ trợ game PS2 trên PS3:** `PS3xPAD` VSH chỉ chạy ở XMB và game PS3.
- **Độ trễ nền còn lại:** `PS3xPAD` chạy trên luồng VSH chia sẻ PPU với game, và `bluetooth.default.so` trên Android 8.1 gốc vẫn vào `BTA_DM_PM_SNIFF2` (`18,75–33,75 ms`) sau 30 giây.
- **Không cập nhật firmware tay Xbox One S (`045e:02fd`) lên 5.x** trên Android 8.1 (sẽ chuyển từ BT Classic sang BLE).
