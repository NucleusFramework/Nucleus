#!/bin/bash
# secure-storage torture on an Android device or emulator (examples/secure-storage-android-demo):
# seeded fuzz rounds, a 16-coroutine storm, and a writer process SIGKILLed mid-write again and
# again. Every seed is printed; replay one with SEED=<seed> ROUNDS=1.
#
# Usage: examples/secure-storage-android-demo/scripts/torture.sh
#        ANDROID_SERIAL=<serial> SEED=<seed> ROUNDS=<n> STEPS=<n> KILLS=<n> …/torture.sh
# Exits non-zero when a suite fails.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../../.." && pwd)"
PACKAGE="dev.nucleusframework.securestorageandroiddemo"
APK="$ROOT/examples/secure-storage-android-demo/build/outputs/apk/debug/secure-storage-android-demo-debug.apk"
TAG="SecureStorageE2E"
ROUNDS="${ROUNDS:-5}"
STEPS="${STEPS:-400}"
KILLS="${KILLS:-10}"
SEED="${SEED:-$(( (RANDOM << 30) ^ (RANDOM << 15) ^ RANDOM ))}"

"$ROOT/gradlew" -p "$ROOT" :examples:secure-storage-android-demo:assembleDebug --console=plain -q
adb install -r "$APK" >/dev/null
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard >/dev/null 2>&1 || true

FAILURES=0

# Runs suites with a seed; prints their RESULT lines and counts failures.
run_suites() {
    local suites="$1" seed="$2"
    adb logcat -c
    adb shell am start -W -n "$PACKAGE/.MainActivity" --es suite "$suites" --es seed "$seed" --es steps "$STEPS" >/dev/null
    local waited=0
    while ! adb logcat -d -s "$TAG:I" | grep -q "DONE pass="; do
        sleep 1
        waited=$((waited + 1))
        if [ "$waited" -ge 600 ]; then
            echo "TIMEOUT $suites seed=$seed" >&2
            FAILURES=$((FAILURES + 1))
            return
        fi
    done
    adb logcat -d -s "$TAG:I" | sed -n 's/^.*SecureStorageE2E: //p' | grep -a -E "^RESULT"
    local failed
    failed="$(adb logcat -d -s "$TAG:I" | sed -n 's/^.*DONE pass=[0-9]* fail=\([0-9]*\).*/\1/p' | tail -1)"
    FAILURES=$((FAILURES + ${failed:-1}))
}

adb shell am force-stop "$PACKAGE"
for round in $(seq 0 $((ROUNDS - 1))); do
    seed=$((SEED + round))
    echo "[torture] secure-storage android fuzz+storm seed=$seed"
    run_suites torture-fuzz,torture-storm "$seed"
done

# The writer runs in :writer; SIGKILL it at a random instant (from the app itself:
# Process.killProcess, same uid), then check what survived.
for kill in $(seq 1 "$KILLS"); do
    run_suites torture-kill-start "$SEED"
    sleep "0.$(( (SEED + kill) % 9 + 1 ))"
    run_suites torture-kill-now "$SEED"
    run_suites torture-kill-check "$SEED"
done

adb shell am force-stop "$PACKAGE"
if [ "$FAILURES" -ne 0 ]; then
    echo "secure-storage Android torture: $FAILURES failure(s) (seed $SEED)" >&2
    exit 1
fi
echo "secure-storage Android torture: all passed (seed $SEED)"
