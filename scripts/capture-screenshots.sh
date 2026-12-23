#!/usr/bin/env bash
#
# Capture Nightzuku screenshots on a running emulator.
#
# Usage: ./scripts/capture-screenshots.sh <phone|wearos|tv>
#
# Expects:
#   - a disposable emulator visible to adb (both APKs are reinstalled)
#   - artifacts/apk/nightzuku-debug.apk
#   - artifacts/apk/shizutest-debug.apk
#
# The emulator gets ShizuTest pre-granted in the server config so the
# UI shows "Authorized 1 application" instead of an empty app list.

set -euo pipefail

SCREEN="${1:?usage: capture-screenshots.sh <phone|wearos|tv>}"
ADB="${ADB:-adb}"
OUT_DIR="artifacts/screenshots/${SCREEN}"
MANAGER_PKG="kerneldroid.nightzuku"
TEST_PKG="kerneldroid.shizutest"

MANAGER_APK="artifacts/apk/nightzuku-debug.apk"
TEST_APK="artifacts/apk/shizutest-debug.apk"

case "$SCREEN" in
    phone|wearos|tv) ;;
    *) echo "Unknown screen profile: $SCREEN" >&2; exit 2 ;;
esac

log() { echo "[screenshots:${SCREEN}] $*"; }
adb_shell() { "$ADB" shell "$@"; }

# This fixture resets both apps and the test server. Never target a phone.
timeout 60 "$ADB" wait-for-device
if [[ "$(adb_shell getprop ro.boot.qemu | tr -d '\r')" != 1 &&
      "$(adb_shell getprop ro.kernel.qemu | tr -d '\r')" != 1 ]]; then
    echo "Screenshot capture requires a disposable Android emulator." >&2
    exit 1
fi
adb_shell settings put secure user_setup_complete 1
adb_shell settings put global device_provisioned 1
adb_shell settings put global window_animation_scale 0 || true
adb_shell settings put global transition_animation_scale 0 || true
adb_shell settings put global animator_duration_scale 0 || true
adb_shell settings put system screen_off_timeout 2147483647 || true
if [[ "$SCREEN" == "wearos" ]]; then
    adb_shell settings put global stay_on_while_plugged_in 0 || true
else
    adb_shell svc power stayon true || true
fi
adb_shell input keyevent KEYCODE_WAKEUP || true
adb_shell wm dismiss-keyguard || true

log "installing APKs"
"$ADB" uninstall "$MANAGER_PKG" >/dev/null 2>&1 || true
"$ADB" uninstall "$TEST_PKG" >/dev/null 2>&1 || true
"$ADB" install -g "$MANAGER_APK" >/dev/null
"$ADB" install -g "$TEST_APK" >/dev/null

log "pre-granting shizutest in the server config"
TEST_UID="$(adb_shell pm list packages -U "$TEST_PKG" | tr -d '\r' \
    | sed -n 's/.*uid:\([0-9]\{1,\}\).*/\1/p' | head -n 1)"
if [ -z "$TEST_UID" ]; then
    echo "[screenshots:${SCREEN}] could not resolve ${TEST_PKG} uid" >&2
    exit 1
fi
adb_shell "mkdir -p /data/user_de/0/com.android.shell"
adb_shell "cat > /data/user_de/0/com.android.shell/shizuku.json" <<JSON
{"version":3,"packages":[{"uid":${TEST_UID},"flags":2,"packages":["${TEST_PKG}"],"lastConnectedAt":0}],"nightDogEnabled":false,"accessPaused":false}
JSON
adb_shell chmod 600 /data/user_de/0/com.android.shell/shizuku.json

adb_shell "rm -f /data/local/tmp/nightzuku_smart.log /data/user_de/0/com.android.shell/nightzuku_smart.log" || true

log "starting the Nightzuku server as shell"
MANAGER_APK_PATH="$(adb_shell pm path "$MANAGER_PKG" | head -n 1 | sed 's/^package://' | tr -d '\r')"
DEVICE_ABI="$(adb_shell getprop ro.product.cpu.abi | tr -d '\r')"
STARTER="$(dirname "$MANAGER_APK_PATH")/lib/${DEVICE_ABI}/libshizuku.so"
if ! adb_shell "test -f '$STARTER'"; then
    echo "[screenshots:${SCREEN}] starter not found at ${STARTER}" >&2
    exit 1
fi
adb_shell "'$STARTER' --apk='$MANAGER_APK_PATH'" || true

for _ in $(seq 1 60); do
    if adb_shell pidof shizuku_server >/dev/null 2>&1; then
        log "shizuku_server is up"
        break
    fi
    sleep 1
done
if ! adb_shell pidof shizuku_server >/dev/null 2>&1; then
    echo "[screenshots:${SCREEN}] shizuku_server did not start" >&2
    exit 1
fi

# Enter through the launcher; the capture screens are private.
timeout 60 "$ADB" shell am start -W -n "$MANAGER_PKG/moe.shizuku.manager.MainActivity"
if ! ADB="$ADB" python3 .github/scripts/screenshots.py "$SCREEN" "$OUT_DIR"; then
    mkdir -p "$OUT_DIR"
    "$ADB" exec-out screencap -p > "${OUT_DIR}/failure_screen.png" 2>/dev/null || true
    "$ADB" shell "uiautomator dump /data/local/tmp/nightzuku-fail.xml >/dev/null 2>&1 && cat /data/local/tmp/nightzuku-fail.xml" > "${OUT_DIR}/failure_ui.xml" 2>/dev/null || true
    "$ADB" logcat -d -v threadtime > "${OUT_DIR}/failure_logcat.txt" 2>/dev/null || true
    exit 1
fi
