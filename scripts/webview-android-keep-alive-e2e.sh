#!/usr/bin/env bash
# E2E for a factory-supplied WebView kept across Compose navigation in the webview module's
# Android backend (#1000), on a device or emulator:
#   ANDROID_SERIAL=emulator-5554 scripts/webview-android-keep-alive-e2e.sh
#
# Starts examples/webview-android-demo's KeepAliveActivity, whose app-held WebView comes from
# LocalWebViewFactory, and reads the page's `document.title` (`page:<id>:<taps>`) from logcat
# (`KEEP TITLE …`, tag WebViewDemo):
#   shown      the supplied WebView is displayed and the state follows it
#   tap        a tap on the page reaches it
#   back       after leaving the screen and coming back: the app is alive, the same page (same id
#              and tap count, not reloaded) is reported, and a tap still reaches it
# Before the fix the WebView supplied through LocalWebViewFactory was never displayed, and one
# passed to ActualWebView was destroyed when its composable left.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PKG=dev.nucleusframework.webviewandroiddemo
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
FAILURES=0

check() { # <label> <condition result 0/1>
    if [ "$2" = 0 ]; then echo "CHECK ok   $1"; else echo "CHECK fail $1"; FAILURES=$((FAILURES + 1)); fi
}

if [ "${SKIP_INSTALL:-}" != 1 ]; then
    (cd "$ROOT" && ./gradlew -q :examples:webview-android-demo:installDebug)
fi

adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard

dump() { # → $WORK/ui.xml
    adb shell uiautomator dump /sdcard/nucleus-e2e-ui.xml > /dev/null 2>&1 || true
    adb exec-out cat /sdcard/nucleus-e2e-ui.xml > "$WORK/ui.xml"
}

# Centre of the node whose text starts with $1, or nothing.
center() {
    python3 -I - "$WORK/ui.xml" "$1" << 'EOF'
import re, sys, xml.etree.ElementTree as ET
try:
    root = ET.parse(sys.argv[1]).getroot()
except ET.ParseError:
    sys.exit(0)
for n in root.iter('node'):
    if (n.get('text') or '').startswith(sys.argv[2]):
        x1, y1, x2, y2 = map(int, re.findall(r'\d+', n.get('bounds')))
        print((x1 + x2) // 2, (y1 + y2) // 2)
        break
EOF
}

last_title() { adb logcat -d -s WebViewDemo:I | sed -n 's/.*KEEP TITLE //p' | tail -1; }

wait_title() { # <regex>, up to 15 s
    for _ in $(seq 15); do
        last_title | grep -qE "$1" && return 0
        sleep 1
    done
    return 1
}

alive() { [ -n "$(adb shell pidof "$PKG" | tr -d '\r')" ]; }

read -r WIDTH HEIGHT < <(adb shell wm size | sed -n 's/.*: \([0-9]*\)x\([0-9]*\).*/\1 \2/p' | tail -1)
tap_page() { adb shell input tap $((WIDTH / 2)) $((HEIGHT * 2 / 3)); }

adb logcat -c
adb shell am start -W -S -n "$PKG/.KeepAliveActivity" > /dev/null

wait_title '^page:[a-z0-9]+:0$' || true
first="$(last_title)"
check "shown: the supplied WebView loads its page ($first)" "$(echo "$first" | grep -qE '^page:[a-z0-9]+:0$'; echo $?)"
id="$(echo "$first" | cut -d: -f2)"

tap_page
wait_title "^page:$id:1$" || true
check "tap: the page counts it ($(last_title))" "$([ "$(last_title)" = "page:$id:1" ]; echo $?)"

dump
toggle="$(center toggle)"
adb shell input tap $toggle
sleep 2
adb logcat -c
adb shell input tap $toggle
sleep 3

check "back: the app is alive" "$(alive; echo $?)"
wait_title "^page:" || true
check "back: same page, not reloaded ($(last_title))" "$([ "$(last_title)" = "page:$id:1" ]; echo $?)"
tap_page
wait_title "^page:$id:2$" || true
check "back: the page still counts taps ($(last_title))" "$([ "$(last_title)" = "page:$id:2" ]; echo $?)"
check "back: the factory handed the kept WebView back" \
    "$(adb logcat -d -s WebViewDemo:I | grep -q 'KEEP FACTORY reused'; echo $?)"

adb logcat -d | grep -E 'FATAL EXCEPTION|AndroidRuntime' | head -20 || true
adb shell rm -f /sdcard/nucleus-e2e-ui.xml
echo "DONE failures=$FAILURES"
[ "$FAILURES" = 0 ]
