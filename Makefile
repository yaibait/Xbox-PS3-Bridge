-include local.mk

SDK ?= $(HOME)/Android/Sdk
NDK ?= $(lastword $(sort $(wildcard $(SDK)/ndk/*)))
BUILD_TOOLS ?= $(lastword $(sort $(wildcard $(SDK)/build-tools/*)))
ANDROID_JAR ?= $(lastword $(sort $(wildcard $(SDK)/platforms/android-*/android.jar)))
JAVAC ?= $(shell command -v javac 2>/dev/null || echo $(HOME)/Applications/android-studio/jbr/bin/javac)
KEYSTORE ?= $(HOME)/.android/debug.keystore
HOST_TAG ?= $(shell [ "$$(uname -s)" = "Darwin" ] && echo darwin-x86_64 || echo linux-x86_64)

# Target ABI for the native daemon (override for ARM64, e.g. aarch64-linux-android28-clang)
TARGET_CC ?= armv7a-linux-androideabi27-clang
MIN_API ?= 27
CC := $(NDK)/toolchains/llvm/prebuilt/$(HOST_TAG)/bin/$(TARGET_CC)
CFLAGS := -O2 -Wall -Wextra -Wno-deprecated-declarations -pthread

# Override with ADB="adb -s <SERIAL>" (or put it in local.mk, which is gitignored)
ADB ?= adb
DEVICE_DIR := /data/local/x360w
APK := xbox-ps3-bridge.apk
BUILD := app/build

.PHONY: all build apk push install clean check

all: build apk

check:
	@test -n "$(NDK)" -a -d "$(NDK)" || { echo "Error: Android NDK not found under $(SDK)/ndk (set NDK=...)"; exit 1; }
	@test -x "$(CC)" || { echo "Error: compiler not found: $(CC)"; exit 1; }
	@test -n "$(BUILD_TOOLS)" -a -d "$(BUILD_TOOLS)" || { echo "Error: Android build-tools not found (set BUILD_TOOLS=...)"; exit 1; }
	@test -n "$(ANDROID_JAR)" -a -f "$(ANDROID_JAR)" || { echo "Error: android.jar not found (set ANDROID_JAR=...)"; exit 1; }
	@test -x "$(JAVAC)" || { echo "Error: javac not found (set JAVAC=...)"; exit 1; }

build: x360w_bridge

x360w_bridge: x360w_bridge.c
	$(CC) $(CFLAGS) -o $@ $<

$(KEYSTORE):
	mkdir -p $(dir $(KEYSTORE))
	keytool -genkeypair -v -keystore $(KEYSTORE) -storepass android \
		-alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 \
		-validity 10000 -dname "CN=Android Debug,O=Android,C=US"

apk: x360w_bridge $(KEYSTORE)
	rm -rf $(BUILD) $(APK) $(APK).idsig
	mkdir -p $(BUILD)/assets $(BUILD)/gen $(BUILD)/classes $(BUILD)/dex
	cp x360w_bridge scripts/x360w-mode.sh scripts/adb-mode.sh scripts/idle-watchdog.sh scripts/98-x360w-autostart.sh $(BUILD)/assets/
	$(BUILD_TOOLS)/aapt2 compile --dir app/res -o $(BUILD)/res.zip
	$(BUILD_TOOLS)/aapt2 link -o $(BUILD)/unaligned.apk -I $(ANDROID_JAR) \
		--manifest app/AndroidManifest.xml -A $(BUILD)/assets \
		--java $(BUILD)/gen $(BUILD)/res.zip --auto-add-overlay
	$(JAVAC) -source 11 -target 11 -Xlint:deprecation -Xlint:unchecked -Xlint:-options \
		-classpath $(ANDROID_JAR) \
		-d $(BUILD)/classes $$(find app/src $(BUILD)/gen -name '*.java')
	$(BUILD_TOOLS)/d8 --min-api $(MIN_API) --lib $(ANDROID_JAR) --output $(BUILD)/dex \
		$$(find $(BUILD)/classes -name '*.class')
	python3 -c "import zipfile; z=zipfile.ZipFile('$(BUILD)/unaligned.apk','a'); z.write('$(BUILD)/dex/classes.dex','classes.dex',zipfile.ZIP_STORED); z.close()"
	$(BUILD_TOOLS)/zipalign -f -p 4 $(BUILD)/unaligned.apk $(BUILD)/aligned.apk
	$(BUILD_TOOLS)/apksigner sign --ks $(KEYSTORE) --ks-pass pass:android \
		--key-pass pass:android --ks-key-alias androiddebugkey \
		--v1-signing-enabled true --v2-signing-enabled true \
		--out $(APK) $(BUILD)/aligned.apk
	rm -f $(APK).idsig
	ls -lh $(APK)

push: x360w_bridge
	$(ADB) shell 'su -c "mkdir -p $(DEVICE_DIR)"'
	$(ADB) push x360w_bridge /data/local/tmp/x360w_bridge
	$(ADB) push scripts/x360w-mode.sh /data/local/tmp/x360w-mode.sh
	$(ADB) push scripts/adb-mode.sh /data/local/tmp/adb-mode.sh
	$(ADB) push scripts/idle-watchdog.sh /data/local/tmp/idle-watchdog.sh
	$(ADB) push scripts/98-x360w-autostart.sh /data/local/tmp/98-x360w-autostart.sh
	$(ADB) shell 'su -c "mv -f /data/local/tmp/x360w_bridge /data/local/tmp/x360w-mode.sh /data/local/tmp/adb-mode.sh /data/local/tmp/idle-watchdog.sh /data/local/tmp/98-x360w-autostart.sh $(DEVICE_DIR)/ && chmod 0755 $(DEVICE_DIR)/*"'

install: push apk
	$(ADB) install -r $(APK)

clean:
	rm -rf x360w_bridge $(APK) $(APK).idsig $(BUILD)
