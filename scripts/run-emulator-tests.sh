#!/usr/bin/env bash
#
# Run Nightzuku end-to-end verification on a disposable Android emulator.
#
# Checks:
#   1. Enforcing SELinux baseline
#   2. Server startup (uid 2000, u:r:shell:s0) with NightDog enabled
#   3. Dual-wire ShizuTest diagnostics suite (11 tests via NightTestProvider)
#   4. rish execution from private temp dir + shared-storage refusal check
#   5. NightDog stability (no spurious kills) + starter crash respawn
#   6. Offline restart & Standby/Resume with Wi-Fi disabled (via Settings & Home UI)
#   7. Clean stop (stays stopped beyond NightDog grace period)
#   8. SELinux avc: denied & FATAL EXCEPTION audit across the entire run
#
# Expects:
#   - a disposable emulator visible to adb (never targets a physical device)
#   - artifacts/apk/nightzuku-debug.apk
#   - artifacts/apk/shizutest-debug.apk

set -euo pipefail

ADB="${ADB:-adb}"
OUT_DIR="artifacts/emulator"
MANAGER_PKG="kerneldroid.nightzuku"
TEST_PKG="kerneldroid.shizutest"
MANAGER_APK="artifacts/apk/nightzuku-debug.apk"
TEST_APK="artifacts/apk/shizutest-debug.apk"
RISH_DIR="/data/local/tmp/nightzuku_rish_test"
SMART_LOG_PATH="/data/user_de/0/com.android.shell/nightzuku_smart.log"

mkdir -p "$OUT_DIR"
SUMMARY_FILE="${OUT_DIR}/SUMMARY.md"
PASS_COUNT=0
FAIL_COUNT=0
WARN_COUNT=0

log() { echo "[emulator-tests] $*"; }
adb_shell() { "$ADB" shell "$@" | tr -d '\r'; }

record_pass() {
    PASS_COUNT=$((PASS_COUNT + 1))
    echo "- **PASS:** $1" >> "$SUMMARY_FILE"
    log "PASS: $1"
}

record_fail() {
    FAIL_COUNT=$((FAIL_COUNT + 1))
    echo "- **FAIL:** $1" >> "$SUMMARY_FILE"
    log "FAIL: $1"
}

record_warn() {
    WARN_COUNT=$((WARN_COUNT + 1))
    echo "- **WARN:** $1" >> "$SUMMARY_FILE"
    log "WARN: $1"
}

snapshot_screen() {
    local name="$1"
    "$ADB" exec-out screencap -p > "${OUT_DIR}/${name}.png" 2>/dev/null || true
}

dump_ui() {
    local name="$1"
    local remote="/data/local/tmp/uidump.xml"
    adb_shell "rm -f '$remote' && uiautomator dump '$remote'" >/dev/null 2>&1 || true
    "$ADB" pull "$remote" "${OUT_DIR}/${name}.xml" >/dev/null 2>&1 || true
}

# Print "x y" center of the first node whose text or content-desc matches, or return 1.
find_ui_center() {
    local xml_file="$1"
    local target="$2"
    python3 - "$xml_file" "$target" <<'PY'
import re, sys, xml.etree.ElementTree as ET

xml_path, target = sys.argv[1], sys.argv[2]
try:
    root = ET.parse(xml_path).getroot()
except Exception:
    sys.exit(1)

for match_mode in ("exact", "contains"):
    for node in root.iter("node"):
        text = (node.attrib.get("text") or "").strip()
        desc = (node.attrib.get("content-desc") or "").strip()
        if match_mode == "exact":
            ok = (text == target or desc == target)
        else:
            ok = (target.lower() in text.lower() or target.lower() in desc.lower())
        if ok:
            bounds = node.attrib.get("bounds", "")
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds)
            if m:
                x1, y1, x2, y2 = map(int, m.groups())
                print((x1 + x2) // 2, (y1 + y2) // 2)
                sys.exit(0)
sys.exit(1)
PY
}

tap_ui_text() {
    local target="$1"
    local attempts="${2:-6}"
    local dump_name="$3"
    local i coords x y
    for i in $(seq 1 "$attempts"); do
        dump_ui "${dump_name}_${i}"
        if coords="$(find_ui_center "${OUT_DIR}/${dump_name}_${i}.xml" "$target")"; then
            read -r x y <<< "$coords"
            log "tapping '${target}' at (${x}, ${y})"
            adb_shell "input tap ${x} ${y}" >/dev/null
            sleep 1
            return 0
        fi
        sleep 1
    done
    return 1
}

wait_for_ui_text() {
    local target="$1"
    local timeout_s="${2:-20}"
    local dump_name="$3"
    local i
    for i in $(seq 1 "$timeout_s"); do
        dump_ui "${dump_name}"
        if find_ui_center "${OUT_DIR}/${dump_name}.xml" "$target" >/dev/null 2>&1; then
            return 0
        fi
        sleep 1
    done
    return 1
}

scroll_and_tap_ui_text() {
    local target="$1"
    local dump_name="$2"
    local step
    for step in 1 2 3 4 5; do
        dump_ui "${dump_name}_${step}"
        if coords="$(find_ui_center "${OUT_DIR}/${dump_name}_${step}.xml" "$target")"; then
            read -r x y <<< "$coords"
            log "tapping '${target}' at (${x}, ${y})"
            adb_shell "input tap ${x} ${y}" >/dev/null
            sleep 1
            return 0
        fi
        adb_shell "input swipe 540 1750 540 650 300" >/dev/null || true
        sleep 1
    done
    return 1
}

wait_for_server_pid() {
    local timeout_s="${1:-45}"
    local exclude_pid="${2:-}"
    local i pid
    for i in $(seq 1 "$timeout_s"); do
        pid="$(adb_shell pidof shizuku_server 2>/dev/null || true)"
        pid="$(echo "$pid" | awk '{print $1}')"
        if [[ -n "$pid" && "$pid" != "$exclude_pid" ]]; then
            echo "$pid"
            return 0
        fi
        sleep 1
    done
    return 1
}

wait_for_server_stopped() {
    local timeout_s="${1:-20}"
    local i pid
    for i in $(seq 1 "$timeout_s"); do
        pid="$(adb_shell pidof shizuku_server 2>/dev/null || true)"
        if [[ -z "$pid" ]]; then
            return 0
        fi
        sleep 1
    done
    return 1
}

wait_for_rish_ready() {
    local timeout_s="${1:-30}"
    local i out
    for i in $(seq 1 "$timeout_s"); do
        out="$(adb_shell "RISH_APPLICATION_ID='${MANAGER_PKG}' timeout 10 sh '${RISH_DIR}/rish' -c 'echo READY' </dev/null" 2>&1 || true)"
        if echo "$out" | grep -q "READY"; then
            return 0
        fi
        sleep 1
    done
    return 1
}

wait_for_shizutest_binder() {
    local timeout_s="${1:-30}"
    local i
    for i in $(seq 1 "$timeout_s"); do
        if "$ADB" logcat -d 2>/dev/null | grep -q "send binder (NIGHTZUKU) to user app ${TEST_PKG}"; then
            sleep 1
            return 0
        fi
        sleep 1
    done
    return 1
}

run_rish_check() {
    local label="$1"
    local out
    if out="$(adb_shell "RISH_APPLICATION_ID='${MANAGER_PKG}' timeout 20 sh '${RISH_DIR}/rish' -c 'id; echo RISH_OK' </dev/null" 2>&1)"; then
        echo "$out" > "${OUT_DIR}/rish_${label}.txt"
        if echo "$out" | grep -q "RISH_OK" && echo "$out" | grep -q "uid=2000"; then
            record_pass "rish (${label}): executed as uid=2000 and returned RISH_OK"
            return 0
        fi
        record_fail "rish (${label}): unexpected output: ${out}"
        return 1
    else
        echo "$out" > "${OUT_DIR}/rish_${label}.txt"
        record_fail "rish (${label}): non-zero exit: ${out}"
        return 1
    fi
}

dismiss_startup_dialogs_if_present() {
    local round coords x y xml_path
    for round in 1 2 3; do
        xml_path="${OUT_DIR}/home_check_${round}.xml"
        dump_ui "home_check_${round}"
        if coords="$(find_ui_center "$xml_path" "Got it")"; then
            read -r x y <<< "$coords"
            log "dismissing stub notice at (${x}, ${y})"
            adb_shell "input tap ${x} ${y}" >/dev/null
            sleep 1
            continue
        fi
        if find_ui_center "$xml_path" "Debug Logs" >/dev/null 2>&1; then
            if grep -q "SERVER_PROCESS_CRASH" "$xml_path" 2>/dev/null && [[ "$DEBUG_LOG_DIALOG_SEEN" == "0" ]]; then
                DEBUG_LOG_DIALOG_SEEN=1
                snapshot_screen "00_debug_logs_crash_snapshot"
                record_pass "Manager auto-surfaced RUST_STARTER crash snapshot in Debug Logs dialog"
            fi
            if coords="$(find_ui_center "$xml_path" "Close")"; then
                read -r x y <<< "$coords"
                log "dismissing Debug Logs dialog at (${x}, ${y})"
                adb_shell "input tap ${x} ${y}" >/dev/null
                sleep 1
                continue
            fi
        fi
        break
    done
}

DEBUG_LOG_DIALOG_SEEN=0

# Start report header
{
    echo "# Nightzuku Emulator Test Summary"
    echo ""
    echo "## Results"
} > "$SUMMARY_FILE"

# Guard against running on a physical device
timeout 60 "$ADB" wait-for-device
if [[ "$(adb_shell getprop ro.boot.qemu)" != "1" &&
      "$(adb_shell getprop ro.kernel.qemu)" != "1" ]]; then
    echo "Refusing to run on a non-emulator device." >&2
    exit 1
fi

SDK_INT="$(adb_shell getprop ro.build.version.sdk)"
RELEASE="$(adb_shell getprop ro.build.version.release)"
ABI="$(adb_shell getprop ro.product.cpu.abi)"
ENFORCE="$(adb_shell getenforce)"
{
    echo ""
    echo "Environment: Android ${RELEASE} (API ${SDK_INT}), ABI ${ABI}, SELinux ${ENFORCE}"
    echo ""
} >> "${OUT_DIR}/env.txt"
log "device ready: Android ${RELEASE} (API ${SDK_INT}), ABI ${ABI}, SELinux=${ENFORCE}"

if [[ "$ENFORCE" == "Enforcing" ]]; then
    record_pass "SELinux mode is Enforcing"
else
    record_warn "SELinux mode is ${ENFORCE} (expected Enforcing)"
fi

# Basic emulator prep
adb_shell settings put secure user_setup_complete 1
adb_shell settings put global device_provisioned 1
adb_shell settings put global window_animation_scale 0 || true
adb_shell settings put global transition_animation_scale 0 || true
adb_shell settings put global animator_duration_scale 0 || true
adb_shell settings put system screen_off_timeout 2147483647 || true
adb_shell svc power stayon true || true
adb_shell input keyevent KEYCODE_WAKEUP || true
adb_shell wm dismiss-keyguard || true
"$ADB" logcat -c || true

# Install APKs
log "installing APKs"
"$ADB" uninstall "$MANAGER_PKG" >/dev/null 2>&1 || true
"$ADB" uninstall "$TEST_PKG" >/dev/null 2>&1 || true
"$ADB" install -g "$MANAGER_APK" >/dev/null
"$ADB" install -g "$TEST_APK" >/dev/null

# Pre-grant shizutest and enable NightDog in server config
TEST_UID="$(adb_shell pm list packages -U "$TEST_PKG" \
    | sed -n 's/.*uid:\([0-9]\{1,\}\).*/\1/p' | head -n 1)"
if [[ -z "$TEST_UID" ]]; then
    record_fail "Could not resolve UID for ${TEST_PKG}"
    exit 1
fi
adb_shell "mkdir -p /data/user_de/0/com.android.shell"
adb_shell "cat > /data/user_de/0/com.android.shell/shizuku.json" <<JSON
{"version":3,"packages":[{"uid":${TEST_UID},"flags":2,"packages":["${TEST_PKG}"],"lastConnectedAt":0}],"nightDogEnabled":true,"accessPaused":false}
JSON
adb_shell chmod 600 /data/user_de/0/com.android.shell/shizuku.json
adb_shell "rm -f /data/local/tmp/nightzuku_smart.log ${SMART_LOG_PATH}" || true

# Extract rish assets from APK
rm -rf "${OUT_DIR}/rish_assets" && mkdir -p "${OUT_DIR}/rish_assets"
unzip -p "$MANAGER_APK" "assets/rish" > "${OUT_DIR}/rish_assets/rish"
unzip -p "$MANAGER_APK" "assets/rish_shizuku.dex" > "${OUT_DIR}/rish_assets/rish_shizuku.dex"
adb_shell "rm -rf '${RISH_DIR}' && mkdir -p '${RISH_DIR}'"
"$ADB" push "${OUT_DIR}/rish_assets/rish" "${RISH_DIR}/rish" >/dev/null
"$ADB" push "${OUT_DIR}/rish_assets/rish_shizuku.dex" "${RISH_DIR}/rish_shizuku.dex" >/dev/null
adb_shell "chmod 755 '${RISH_DIR}/rish' && chmod 400 '${RISH_DIR}/rish_shizuku.dex'"

# Start server via libshizuku.so as ADB shell
log "starting Nightzuku server"
MANAGER_APK_PATH="$(adb_shell pm path "$MANAGER_PKG" | head -n 1 | sed 's/^package://')"
STARTER="$(dirname "$MANAGER_APK_PATH")/lib/${ABI}/libshizuku.so"
if ! adb_shell "test -f '$STARTER'"; then
    record_fail "Starter binary missing at ${STARTER}"
    exit 1
fi
adb_shell "'$STARTER' --apk='$MANAGER_APK_PATH'" || true

PID_INITIAL="$(wait_for_server_pid 45 || true)"
if [[ -n "$PID_INITIAL" ]]; then
    SERVER_CTX="$(adb_shell "ps -AZf | grep -E 'shizuku_server|libshizuku'" || true)"
    echo "$SERVER_CTX" > "${OUT_DIR}/ps_initial.txt"
    record_pass "shizuku_server started (PID ${PID_INITIAL})"
    if wait_for_rish_ready 30; then
        record_pass "shizuku_server became ready for rish IPC"
    else
        record_fail "shizuku_server did not become ready for rish IPC within 30s"
    fi
else
    record_fail "shizuku_server did not start within 45s"
fi

# Launch ShizuTest first and wait for Nightzuku binder delivery, then run full diagnostics via NightTestProvider
log "running ShizuTest dual-wire diagnostics suite"
timeout 30 "$ADB" shell am start -W -n "${TEST_PKG}/.MainActivity" >/dev/null 2>&1 || true
if ! wait_for_shizutest_binder 30; then
    record_warn "Timed out waiting for Nightzuku binder delivery log for ${TEST_PKG}; proceeding anyway"
fi
SHIZUTEST_OUT="$(adb_shell "content call --uri content://${TEST_PKG}.nightzuku --method run_diagnostics" 2>&1 || true)"
echo "$SHIZUTEST_OUT" > "${OUT_DIR}/shizutest_call.txt"
if echo "$SHIZUTEST_OUT" | grep -q "ok=true" && echo "$SHIZUTEST_OUT" | grep -q "failed=0"; then
    record_pass "ShizuTest dual-wire suite passed (${SHIZUTEST_OUT})"
else
    record_fail "ShizuTest dual-wire suite failed: ${SHIZUTEST_OUT}"
fi
adb_shell "cat /sdcard/Android/data/${TEST_PKG}/files/shizutest_diagnostics.log" > "${OUT_DIR}/shizutest_diagnostics.log" 2>/dev/null || true

# Check rish execution and shared storage refusal
run_rish_check "initial" || true
SHARED_OUT="$(adb_shell "mkdir -p /sdcard/nz_rish_neg && cp '${RISH_DIR}/rish' /sdcard/nz_rish_neg/rish && sh /sdcard/nz_rish_neg/rish -c id 2>&1; rm -rf /sdcard/nz_rish_neg" || true)"
echo "$SHARED_OUT" > "${OUT_DIR}/rish_shared_storage.txt"
if echo "$SHARED_OUT" | grep -qi "Refusing to run rish from shared storage"; then
    record_pass "rish refuses execution from shared storage"
else
    record_fail "rish shared-storage refusal check unexpected: ${SHARED_OUT}"
fi

# Check NightDog stability (15s hold with nightDogEnabled=true)
log "checking NightDog stability (15s)"
sleep 15
PID_AFTER_HOLD="$(adb_shell pidof shizuku_server 2>/dev/null | awk '{print $1}' || true)"
if [[ -n "$PID_INITIAL" && "$PID_AFTER_HOLD" == "$PID_INITIAL" ]]; then
    record_pass "NightDog stability: shizuku_server stayed healthy (PID ${PID_AFTER_HOLD}) for 15s"
else
    record_fail "NightDog stability: PID changed from ${PID_INITIAL:-none} to ${PID_AFTER_HOLD:-none}"
fi

# Test native starter crash recovery (kill -9 shizuku_server)
log "testing native supervisor respawn after kill -9"
if [[ -n "$PID_AFTER_HOLD" ]]; then
    adb_shell "kill -9 ${PID_AFTER_HOLD}" || true
    PID_RESPAWNED="$(wait_for_server_pid 25 "$PID_AFTER_HOLD" || true)"
    if [[ -n "$PID_RESPAWNED" ]]; then
        record_pass "Crash recovery: starter respawned shizuku_server (${PID_AFTER_HOLD} -> ${PID_RESPAWNED})"
        if wait_for_rish_ready 30; then
            run_rish_check "after_crash_respawn" || true
        else
            record_fail "rish (after_crash_respawn): respawned server did not become ready within 30s"
        fi
    else
        record_fail "Crash recovery: shizuku_server did not respawn after kill -9"
    fi
else
    record_fail "Crash recovery skipped (server not running)"
fi

# Disable Wi-Fi for offline restart & standby verification
log "disabling Wi-Fi for offline restart checks"
adb_shell svc wifi disable || true
sleep 2
WIFI_ON="$(adb_shell settings get global wifi_on || true)"
log "wifi_on=${WIFI_ON}"
if [[ "$WIFI_ON" == "0" ]]; then
    record_pass "Wi-Fi disabled (wifi_on=0) before offline restart tests"
else
    record_warn "Wi-Fi state reported as '${WIFI_ON}' (continuing offline checks)"
fi

# Open Manager, dismiss stub notice / crash-snapshot dialog if shown, enable Offline restart -> Standby · 15 minutes
log "launching Nightzuku manager UI"
timeout 60 "$ADB" shell am start -W -n "${MANAGER_PKG}/moe.shizuku.manager.MainActivity" >/dev/null 2>&1 || true
sleep 2
dismiss_startup_dialogs_if_present
snapshot_screen "01_home_before_offline"

# Open Settings -> Startup -> Offline restart -> Standby · 15 minutes
if tap_ui_text "Settings" 5 "open_settings" &&
   scroll_and_tap_ui_text "Startup" "open_startup" &&
   scroll_and_tap_ui_text "Offline restart" "open_offline_setting" &&
   scroll_and_tap_ui_text "Standby · 15 minutes" "select_standby_mode"; then
    snapshot_screen "02_settings_offline_enabled"
    record_pass "Enabled Offline restart (Standby · 15 minutes) in Settings UI"
else
    snapshot_screen "02_settings_failed"
    record_fail "Could not configure Offline restart via Settings UI"
fi

# Return to Home screen
adb_shell input keyevent KEYCODE_BACK >/dev/null || true
sleep 1
adb_shell input keyevent KEYCODE_BACK >/dev/null || true
sleep 1
timeout 30 "$ADB" shell am start -W -n "${MANAGER_PKG}/moe.shizuku.manager.MainActivity" >/dev/null 2>&1 || true
sleep 2
dismiss_startup_dialogs_if_present
snapshot_screen "03_home_offline_ready"

# Verify Offline restart (with Wi-Fi disabled)
PID_BEFORE_OFFLINE="$(adb_shell pidof shizuku_server 2>/dev/null | awk '{print $1}' || true)"
if tap_ui_text "Offline restart" 6 "tap_offline_restart"; then
    PID_AFTER_OFFLINE="$(wait_for_server_pid 30 "$PID_BEFORE_OFFLINE" || true)"
    sleep 2
    snapshot_screen "04_home_after_offline_restart"
    if [[ -n "$PID_AFTER_OFFLINE" ]]; then
        record_pass "Offline restart succeeded without Wi-Fi (PID ${PID_BEFORE_OFFLINE} -> ${PID_AFTER_OFFLINE})"
        if wait_for_rish_ready 30; then
            run_rish_check "after_offline_restart" || true
        else
            record_fail "rish (after_offline_restart): server did not become ready within 30s"
        fi
    else
        record_fail "Offline restart did not bring up a new shizuku_server PID (was ${PID_BEFORE_OFFLINE:-none})"
    fi
else
    snapshot_screen "04_offline_restart_missing_btn"
    record_fail "Offline restart button not found on Home screen"
fi

# Verify Standby -> stays stopped beyond NightDog 8s grace -> Resume offline (with Wi-Fi disabled)
PID_BEFORE_STANDBY="$(adb_shell pidof shizuku_server 2>/dev/null | awk '{print $1}' || true)"
if tap_ui_text "Enter standby" 6 "tap_enter_standby"; then
    if wait_for_server_stopped 20; then
        sleep 12
        snapshot_screen "05_home_in_standby"
        adb_shell "ps -AZf | grep -E 'shizuku_server|libshizuku'" > "${OUT_DIR}/ps_standby.txt" 2>/dev/null || true
        if [[ -z "$(adb_shell pidof shizuku_server 2>/dev/null || true)" ]]; then
            record_pass "Standby kept server stopped for 12s (past NightDog 8s grace period)"
            if tap_ui_text "Resume offline" 6 "tap_resume_offline"; then
                PID_RESUMED="$(wait_for_server_pid 30 "$PID_BEFORE_STANDBY" || true)"
                sleep 2
                snapshot_screen "06_home_after_resume"
                if [[ -n "$PID_RESUMED" ]]; then
                    record_pass "Resume offline succeeded without Wi-Fi (PID ${PID_BEFORE_STANDBY} -> ${PID_RESUMED})"
                    if wait_for_rish_ready 30; then
                        run_rish_check "after_resume" || true
                    else
                        record_fail "rish (after_resume): server did not become ready within 30s"
                    fi
                else
                    record_fail "Resume offline did not bring up a new shizuku_server PID"
                fi
            else
                record_fail "Resume offline button not found in standby state"
            fi
        else
            record_fail "Server unexpectedly restarted during standby"
        fi
    else
        record_fail "shizuku_server did not stop when entering standby"
    fi
else
    record_fail "Enter standby button not found on Home screen"
fi

# Verify deliberate Stop (with confirmation dialog) stays stopped beyond NightDog 8s grace
if tap_ui_text "Stop Nightzuku" 6 "tap_stop"; then
    if tap_ui_text "OK" 4 "tap_stop_confirm"; then
        if wait_for_server_stopped 20; then
            sleep 10
            snapshot_screen "07_home_after_stop"
            if [[ -z "$(adb_shell pidof shizuku_server 2>/dev/null || true)" ]]; then
                record_pass "Stop Nightzuku stayed stopped for 10s (NightDog did not revive)"
            else
                record_fail "shizuku_server unexpectedly revived after Stop Nightzuku"
            fi
        else
            record_fail "shizuku_server did not stop after confirming Stop Nightzuku"
        fi
    else
        snapshot_screen "07_stop_dialog_missing_ok"
        record_fail "Stop Nightzuku confirmation dialog OK button not found"
    fi
else
    record_warn "Stop Nightzuku button not tapped (may already be stopped)"
fi

# Re-enable Wi-Fi (clean state)
adb_shell svc wifi enable || true

# Dump logs, Smart/Debug spool, and SELinux audit
"$ADB" logcat -d -b all -v threadtime > "${OUT_DIR}/logcat.txt" 2>/dev/null || true
adb_shell "cat ${SMART_LOG_PATH}" > "${OUT_DIR}/nightzuku_smart.log" 2>/dev/null || true
adb_shell "ps -AZf | grep -E 'shizuku|nightzuku|rish'" > "${OUT_DIR}/ps_final.txt" 2>/dev/null || true

grep -E "avc:.*denied" "${OUT_DIR}/logcat.txt" > "${OUT_DIR}/avc_all.txt" || true
grep -iE "shizuku|nightzuku|shizutest|rish" "${OUT_DIR}/avc_all.txt" > "${OUT_DIR}/avc_nightzuku.txt" || true
if [[ -s "${OUT_DIR}/avc_nightzuku.txt" ]]; then
    AVC_COUNT="$(wc -l < "${OUT_DIR}/avc_nightzuku.txt" | tr -d ' ')"
    record_fail "Found ${AVC_COUNT} SELinux avc: denied entries related to Nightzuku/Shizuku/ShizuTest/rish (see avc_nightzuku.txt)"
else
    AVC_ALL_COUNT="$(wc -l < "${OUT_DIR}/avc_all.txt" | tr -d ' ')"
    record_pass "No SELinux avc: denied entries for Nightzuku/Shizuku/ShizuTest/rish (${AVC_ALL_COUNT} unrelated system lines in avc_all.txt)"
fi

grep -E "FATAL EXCEPTION|AndroidRuntime:.*E " "${OUT_DIR}/logcat.txt" \
    | grep -iE "nightzuku|shizuku|shizutest|rish" > "${OUT_DIR}/fatal_nightzuku.txt" || true
if [[ -s "${OUT_DIR}/fatal_nightzuku.txt" ]]; then
    record_fail "Found FATAL EXCEPTION related to Nightzuku/Shizuku/rish (see fatal_nightzuku.txt)"
else
    record_pass "No FATAL EXCEPTION in logcat for Nightzuku/Shizuku/rish"
fi

{
    echo ""
    echo "**Totals:** ${PASS_COUNT} passed, ${FAIL_COUNT} failed, ${WARN_COUNT} warnings."
} >> "$SUMMARY_FILE"

cat "$SUMMARY_FILE"
if [[ "$FAIL_COUNT" -gt 0 ]]; then
    exit 1
fi
