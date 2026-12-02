#!/usr/bin/env bash
# E2E for <input type=file> in the webview module's Android backend (#1002), on a device or
# emulator with the Google / AOSP DocumentsUI picker:
#   ANDROID_SERIAL=emulator-5554 scripts/webview-android-file-chooser-e2e.sh
#
# Installs examples/webview-android-demo, pushes three files to Download, then for each of the
# page's inputs taps it, picks in DocumentsUI (found by name in the uiautomator tree) and reads
# what the page saw from logcat (`TITLE <input>:<count>:<names>`, tag WebViewDemo):
#   single     one file
#   cancel     Back out of the picker, then the same input must open it again (WebView opens
#              no new chooser until the previous request was answered)
#   multiple   two files, through DocumentsUI's long-press selection
#   accept     accept="image/*,.pdf": the .txt files must not be offered
# Before the fix, no picker ever opens: the page gets `cancel` at once.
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

printf 'a\n' > "$WORK/nucleus-e2e-a.txt"
printf 'b\n' > "$WORK/nucleus-e2e-b.txt"
# A 1x1 PNG.
printf '\x89PNG\r\n\x1a\n\0\0\0\rIHDR\0\0\0\x01\0\0\0\x01\x08\x02\0\0\0\x90wS\xde\0\0\0\x0cIDATx\x9cc\xf8\xcf\xc0\0\0\x03\x01\x01\0\xc9\xfe\x92\xef\0\0\0\0IEND\xaeB`\x82' > "$WORK/nucleus-e2e-c.png"
for f in nucleus-e2e-a.txt nucleus-e2e-b.txt nucleus-e2e-c.png; do
    adb push -q "$WORK/$f" "/sdcard/Download/$f"
    adb shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file:///sdcard/Download/$f" > /dev/null
done

dump() { # → $WORK/ui.xml
    adb shell uiautomator dump /sdcard/nucleus-e2e-ui.xml > /dev/null 2>&1 || true
    adb exec-out cat /sdcard/nucleus-e2e-ui.xml > "$WORK/ui.xml"
}

# Centre of the node whose text or content-desc is $1, or nothing.
center() {
    python3 -I - "$WORK/ui.xml" "$1" << 'EOF'
import re, sys, xml.etree.ElementTree as ET
try:
    root = ET.parse(sys.argv[1]).getroot()
except ET.ParseError:
    sys.exit(0)
for n in root.iter('node'):
    if sys.argv[2] in (n.get('text'), n.get('content-desc')):
        x1, y1, x2, y2 = map(int, re.findall(r'\d+', n.get('bounds')))
        print((x1 + x2) // 2, (y1 + y2) // 2)
        break
EOF
}

wait_for() { # <text> → its centre, after up to 10 s
    local at=""
    for _ in $(seq 10); do
        dump
        at="$(center "$1")"
        [ -n "$at" ] && break
        sleep 1
    done
    echo "$at"
}

top_activity() { adb shell dumpsys activity activities | grep -m1 topResumedActivity || true; }

last_title() { adb logcat -d -s WebViewDemo:I | sed -n 's/.*TITLE //p' | tail -1; }

# Each <label> is 30vh tall and full width under the "title:" line; a tap on it opens its input.
read -r WIDTH HEIGHT < <(adb shell wm size | sed -n 's/.*: \([0-9]*\)x\([0-9]*\).*/\1 \2/p' | tail -1)
tap_input() { # <index 0..2>
    local top
    top="$(python3 -I - "$WORK/app.xml" << 'EOF'
import re, sys, xml.etree.ElementTree as ET
for n in ET.parse(sys.argv[1]).getroot().iter('node'):
    if (n.get('text') or '').startswith('title:'):
        print(re.findall(r'\d+', n.get('bounds'))[3])
        break
EOF
)"
    adb shell input tap $((WIDTH / 2)) $((top + (HEIGHT - top) * (15 + 30 * $1) / 100))
}

adb logcat -c
adb shell am start -W -S -n "$PKG/.MainActivity" > /dev/null
for _ in $(seq 20); do [ "$(last_title)" = ready ] && break; sleep 1; done
dump
cp "$WORK/ui.xml" "$WORK/app.xml"

# single
tap_input 0
at="$(wait_for nucleus-e2e-a.txt)"
check "single: the picker opens ($(top_activity))" "$([ -n "$at" ]; echo $?)"
[ -n "$at" ] && adb shell input tap $at
sleep 2
check "single: the page gets the file ($(last_title))" "$([ "$(last_title)" = single:1:nucleus-e2e-a.txt ]; echo $?)"

# cancel, then the picker must open again
tap_input 0
at="$(wait_for nucleus-e2e-a.txt)"
adb shell input keyevent KEYCODE_BACK
sleep 2
check "cancel: the page gets cancel ($(last_title))" "$([ "$(last_title)" = single:cancel ]; echo $?)"
tap_input 0
at="$(wait_for nucleus-e2e-a.txt)"
check "cancel: the picker opens again" "$([ -n "$at" ]; echo $?)"
adb shell input keyevent KEYCODE_BACK
sleep 2

# multiple
tap_input 1
at="$(wait_for nucleus-e2e-a.txt)"
if [ -n "$at" ]; then
    adb shell input swipe $at $at 1000
    sleep 1
    dump
    adb shell input tap $(center nucleus-e2e-b.txt)
    sleep 1
    select="$(wait_for Select)"
    [ -n "$select" ] && adb shell input tap $select
fi
sleep 2
check "multiple: the page gets both files ($(last_title))" \
    "$([ "$(last_title)" = multiple:2:nucleus-e2e-a.txt,nucleus-e2e-b.txt ]; echo $?)"

# accept="image/*,.pdf"
tap_input 2
at="$(wait_for nucleus-e2e-c.png)"
check "accept: the PNG is offered" "$([ -n "$at" ]; echo $?)"
check "accept: the .txt files are not" "$([ -z "$(center nucleus-e2e-a.txt)" ]; echo $?)"
[ -n "$at" ] && adb shell input tap $at
sleep 2
check "accept: the page gets the PNG ($(last_title))" "$([ "$(last_title)" = accept:1:nucleus-e2e-c.png ]; echo $?)"

adb shell rm -f /sdcard/Download/nucleus-e2e-a.txt /sdcard/Download/nucleus-e2e-b.txt \
    /sdcard/Download/nucleus-e2e-c.png /sdcard/nucleus-e2e-ui.xml
echo "DONE failures=$FAILURES"
[ "$FAILURES" = 0 ]
