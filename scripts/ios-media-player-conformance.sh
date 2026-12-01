#!/bin/bash
# The media-player conformance suite on the iOS simulator: builds
# examples/media-player-ios-conformance (a bare UIKit app hosting real VideoPlayerSurfaces), runs
# every PlayerConformance scenario in it and prints its CHECK / NOTE / METRIC lines.
#
#   scripts/ios-media-player-conformance.sh [scenario or prefix*] [simulator-udid]   (default: all, the booted one)
#
# The fixtures are read in place (a simulator app sees the Mac's file system); the HTTP 404 comes
# from a server on the Mac's loopback, which the simulator shares.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEMO="$ROOT/examples/media-player-ios-conformance"
APP="$DEMO/build/MediaConformance.app"
BUNDLE_ID="dev.nucleusframework.mediaplayer.iosconformance"
SCENARIO="${1:-}"
UDID="${2:-$(xcrun simctl list devices booted | grep -oE '[0-9A-F-]{36}' | head -1)}"
[ -n "$UDID" ] || { echo "No booted simulator" >&2; exit 1; }
LOG="$(mktemp)"

"$ROOT/gradlew" -p "$ROOT" :examples:media-player-ios-conformance:linkDebugExecutableIosSimulatorArm64 -q
mkdir -p "$APP"
cp "$DEMO/bundle/Info.plist" "$APP/"
cp "$DEMO/build/bin/iosSimulatorArm64/debugExecutable/media-player-ios-conformance.kexe" "$APP/MediaConformance"
codesign -s - --force "$APP" >/dev/null 2>&1
xcrun simctl install "$UDID" "$APP"

# The fixtures over HTTP, for the 404 and the HLS scenarios (HLS fetches whole segments: python's
# server has no byte ranges, so nothing else is played from it).
PORT=$(python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')
python3 -m http.server "$PORT" --bind 127.0.0.1 --directory "$ROOT/media-player/fixtures" >/dev/null 2>&1 &
SERVER=$!
trap 'kill $SERVER 2>/dev/null || true' EXIT

SIMCTL_CHILD_NUCLEUS_MEDIA_FIXTURES="$ROOT/media-player/fixtures" \
SIMCTL_CHILD_NUCLEUS_MEDIA_NOT_FOUND="http://127.0.0.1:$PORT/missing/not-here.mp4" \
SIMCTL_CHILD_NUCLEUS_MEDIA_HTTP="http://127.0.0.1:$PORT" \
SIMCTL_CHILD_NUCLEUS_MEDIA_SCENARIO="$SCENARIO" \
    xcrun simctl launch --console-pty --terminate-running-process "$UDID" "$BUNDLE_ID" > "$LOG" 2>&1 &
APP_PID=$!
for _ in $(seq 1 1200); do grep -q "\[MEDIA\] DONE" "$LOG" && break; sleep 0.5; done
kill "$APP_PID" 2>/dev/null || true
xcrun simctl terminate "$UDID" "$BUNDLE_ID" 2>/dev/null || true

grep "\[MEDIA\]" "$LOG" | sed 's/^.*\[MEDIA\] //'
grep -q "\[MEDIA\] DONE failures=0" "$LOG"
