#!/bin/bash
# secure-storage E2E on an Android device or emulator: builds and installs
# examples/secure-storage-android-demo, runs every suite (multi-process race included), then
# writes a secret, kills the app and reads it back from a new process.
#
# Usage: scripts/secure-storage-android-e2e.sh            (the only connected device)
#        ANDROID_SERIAL=<serial> scripts/secure-storage-android-e2e.sh
# Exits non-zero when a suite fails.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PACKAGE="dev.nucleusframework.securestorageandroiddemo"
APK="$ROOT/examples/secure-storage-android-demo/build/outputs/apk/debug/secure-storage-android-demo-debug.apk"
TAG="SecureStorageE2E"
TIMEOUT_SECONDS="${SECURE_STORAGE_E2E_TIMEOUT:-300}"

"$ROOT/gradlew" -p "$ROOT" :examples:secure-storage-android-demo:assembleDebug --console=plain -q
adb install -r "$APK" >/dev/null

FAILURES=0

# Runs suites (comma-separated, or "all") and prints their RESULT lines.
run_suites() {
    local suites="$1"
    adb logcat -c
    adb shell am start -W -n "$PACKAGE/.MainActivity" --es suite "$suites" >/dev/null
    local waited=0
    while ! adb logcat -d -s "$TAG:I" | grep -q "DONE pass="; do
        sleep 1
        waited=$((waited + 1))
        if [ "$waited" -ge "$TIMEOUT_SECONDS" ]; then
            echo "TIMEOUT waiting for $suites" >&2
            adb logcat -d -s "$TAG:*" | sed 's/^.*: //' >&2
            FAILURES=$((FAILURES + 1))
            return
        fi
    done
    adb logcat -d -s "$TAG:I" | sed -n 's/^.*SecureStorageE2E: //p' | grep -E "^(START|RESULT|DONE)"
    local failed
    failed="$(adb logcat -d -s "$TAG:I" | sed -n 's/^.*DONE pass=[0-9]* fail=\([0-9]*\).*/\1/p' | tail -1)"
    FAILURES=$((FAILURES + ${failed:-1}))
}

# The race starts services, refused to a background app: wake the device and, when it has no
# secure lock screen, dismiss the keyguard (the activity also asks to show over it).
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard >/dev/null 2>&1 || true

adb shell am force-stop "$PACKAGE"
run_suites all

# Persistence across a killed process.
run_suites persist-write
adb shell am force-stop "$PACKAGE"
run_suites persist-read

# Locked device (opt-in: needs a secure lock screen, e.g. `adb shell locksettings set-pin 1234`
# on an emulator, and the device unlocked when the script starts): AfterFirstUnlock must stay
# readable while locked, WhenUnlocked must be refused from Android 15.
if [ "${SECURE_STORAGE_E2E_LOCKED:-0}" = "1" ]; then
    adb shell am force-stop "$PACKAGE"
    run_suites locked-prepare
    adb shell am force-stop "$PACKAGE"
    adb shell input keyevent KEYCODE_SLEEP
    sleep 8
    adb shell input keyevent KEYCODE_WAKEUP
    sleep 2
    run_suites locked-read
fi

adb shell am force-stop "$PACKAGE"
if [ "$FAILURES" -ne 0 ]; then
    echo "secure-storage Android E2E: $FAILURES failure(s)" >&2
    exit 1
fi
echo "secure-storage Android E2E: all suites passed"
