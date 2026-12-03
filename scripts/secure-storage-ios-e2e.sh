#!/bin/bash
# iOS Keychain E2E and torture for `secure-storage` on a booted simulator: links the module's
# iOS test binary with a keychain-access-groups entitlement embedded the way Xcode does for the
# simulator (__TEXT,__entitlements and __ents_der), wraps it in an app, installs and runs it.
# A bare test binary cannot reach the keychain (-25291), nor an app without the entitlement
# (-34018).
#
#   scripts/secure-storage-ios-e2e.sh [simulator-udid]   (default: the booted one)
#
# NUCLEUS_SECURE_STORAGE_SEED replays a run, NUCLEUS_SECURE_STORAGE_ITERATIONS scales the fuzz
# (400 steps per round by default).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BUNDLE_ID="dev.nucleusframework.securestoragetests"
UDID="${1:-$(xcrun simctl list devices booted | grep -oE '[0-9A-F-]{36}' | head -1)}"
[ -n "$UDID" ] || { echo "No booted simulator" >&2; exit 1; }
WORK="$(mktemp -d)"
APP="$WORK/SecureStorageTests.app"
LOG="$WORK/run.log"
trap 'xcrun simctl uninstall "$UDID" "$BUNDLE_ID" >/dev/null 2>&1 || true' EXIT

# The simulator checks no team: any prefix makes a valid access group.
cat > "$WORK/entitlements.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>application-identifier</key><string>SIMULATOR0.$BUNDLE_ID</string>
<key>keychain-access-groups</key><array><string>SIMULATOR0.$BUNDLE_ID</string></array>
</dict></plist>
EOF
derq query -f xml -i "$WORK/entitlements.plist" -o "$WORK/entitlements.der" --raw

"$ROOT/gradlew" -p "$ROOT" :secure-storage:linkDebugTestIosSimulatorArm64 \
    -PsecureStorageIosEntitlements="$WORK" -q 2>&1 | grep -v '^warning: could not open' || true
KEXE="$ROOT/secure-storage/build/bin/iosSimulatorArm64/debugTest/test.kexe"
[ -f "$KEXE" ] || { echo "No test binary at $KEXE" >&2; exit 1; }

mkdir -p "$APP"
cp "$KEXE" "$APP/SecureStorageTests"
cat > "$APP/Info.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleIdentifier</key><string>$BUNDLE_ID</string>
<key>CFBundleExecutable</key><string>SecureStorageTests</string>
<key>CFBundleName</key><string>SecureStorageTests</string>
<key>CFBundlePackageType</key><string>APPL</string>
<key>CFBundleVersion</key><string>1</string>
<key>CFBundleShortVersionString</key><string>1.0</string>
<key>MinimumOSVersion</key><string>15.0</string>
<key>CFBundleSupportedPlatforms</key><array><string>iPhoneSimulator</string></array>
<key>UIDeviceFamily</key><array><integer>1</integer></array>
</dict></plist>
EOF
# Ad-hoc, without --entitlements: the simulator refuses to launch an app signed with them.
codesign -s - --force "$APP" >/dev/null 2>&1
xcrun simctl install "$UDID" "$APP"

SIMCTL_CHILD_NUCLEUS_SECURE_STORAGE_E2E=1 \
SIMCTL_CHILD_NUCLEUS_SECURE_STORAGE_SEED="${NUCLEUS_SECURE_STORAGE_SEED:-}" \
SIMCTL_CHILD_NUCLEUS_SECURE_STORAGE_ITERATIONS="${NUCLEUS_SECURE_STORAGE_ITERATIONS:-}" \
    xcrun simctl launch --console-pty --terminate-running-process "$UDID" "$BUNDLE_ID" > "$LOG" 2>&1 || true

grep -E '^\[ *(RUN|OK|FAILED|PASSED) *\]|^\[torture\]|^\[ios\]' "$LOG" || true
if grep -q '^\[  FAILED  \]' "$LOG" || ! grep -q '^\[  PASSED  \]' "$LOG"; then
    echo "secure-storage iOS E2E FAILED (log: $LOG)" >&2
    exit 1
fi
echo "secure-storage iOS E2E passed"
