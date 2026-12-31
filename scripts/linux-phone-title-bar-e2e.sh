#!/usr/bin/env bash
# System decorations on a phone shell (#1111): GTK's title bar must leave the
# maximized window of an undocked Phosh, come back when the phone is docked, and
# stay where it is on a desktop.
#
# Starts a private headless Phoc (own session bus, own Wayland socket, settings
# in a throwaway keyfile: the user's desktop is never touched), opens
# `LinuxPhoneTitleBarProbeMain` in it and docks / undocks the way Phosh's docked
# manager does (`button-layout` and Phoc's `auto-maximize`).
#
#   phone    undocked: no bar; docked: bar; undocked again: no bar
#   desktop  the same settings without Phosh in XDG_CURRENT_DESKTOP: bar
#
# Needs phoc (its GSettings schema included), dbus-run-session and JDK 25.
# PHOC=<path> picks another binary, GSETTINGS_SCHEMA_DIR its schemas.
# E2E_CLASSPATH=<classpath> skips the Gradle build.
# Usage: scripts/linux-phone-title-bar-e2e.sh
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-25-openjdk-amd64}"
PHOC="${PHOC:-phoc}"
WORK="$(mktemp -d -t nucleus-phone-e2e-XXXXXX)"

for tool in "$PHOC" dbus-run-session gsettings; do
  command -v "$tool" >/dev/null || { echo "SKIP: $tool not installed"; exit 0; }
done

if [ -z "${E2E_CLASSPATH:-}" ]; then
  cat > "$WORK/cp.init.gradle.kts" <<INIT
allprojects {
    if (path == ":window-runtime") {
        tasks.register("printPhoneE2eClasspath") {
            dependsOn("testClasses")
            val cp = project.extensions.getByType<SourceSetContainer>()["test"].runtimeClasspath
            doLast { file("$WORK/cp.txt").writeText(cp.asPath) }
        }
    }
}
INIT
  (cd "$ROOT" && ./gradlew -q --no-configuration-cache \
    -I "$WORK/cp.init.gradle.kts" :window-runtime:printPhoneE2eClasspath) || { echo "FAIL: build"; exit 1; }
  E2E_CLASSPATH="$(cat "$WORK/cp.txt")"
fi
export E2E_CLASSPATH

printf '[core]\n[output:HEADLESS-1]\nmode = 720x1440\nscale = 2\n' > "$WORK/phoc.ini"

# Runs inside Phoc, as its session.
cat > "$WORK/session.sh" <<'SESSION'
#!/usr/bin/env bash
dock() {
  gsettings reset org.gnome.desktop.wm.preferences button-layout
  gsettings set sm.puri.phoc auto-maximize false 2>/dev/null
  gsettings set mobi.phosh.phoc auto-maximize false 2>/dev/null
}
undock() {
  gsettings set org.gnome.desktop.wm.preferences button-layout 'appmenu:'
  gsettings set sm.puri.phoc auto-maximize true 2>/dev/null
  gsettings set mobi.phosh.phoc auto-maximize true 2>/dev/null
}
mark() { echo "== $1"; [ -z "${GRIM:-}" ] || "$GRIM" "$DIR/$1.png"; }
undock
GDK_BACKEND=wayland "$JAVA_HOME/bin/java" -cp "$E2E_CLASSPATH" \
  dev.nucleusframework.window.tao.headful.LinuxPhoneTitleBarProbeMain 2>&1 &
app=$!
for _ in $(seq 1 200); do grep -q '^\[frame\]' "$DIR/log" && break; sleep 0.1; done
sleep 2; mark undocked
dock;   sleep 2; mark docked
undock; sleep 2; mark undocked-again
kill "$app"
kill "$PPID"
SESSION
chmod +x "$WORK/session.sh"

run() { # name, XDG_CURRENT_DESKTOP
  export DIR="$WORK/$1"; mkdir -p "$DIR/config"
  (
    unset DISPLAY WAYLAND_DISPLAY DBUS_SESSION_BUS_ADDRESS
    export GSETTINGS_BACKEND=keyfile XDG_CONFIG_HOME="$DIR/config" XDG_CURRENT_DESKTOP="$2"
    export WLR_BACKENDS=headless WLR_LIBINPUT_NO_DEVICES=1 NO_AT_BRIDGE=1 GTK_USE_PORTAL=0
    exec timeout 60 dbus-run-session -- "$PHOC" --no-xwayland -C "$WORK/phoc.ini" \
      --socket "nucleus-phone-e2e-$$-$1" -E "$WORK/session.sh"
  ) > "$DIR/log" 2>&1
}

run phone Phosh:GNOME & run desktop GNOME & wait

FAILED=0
# Height GTK adds to the content (px) when <mark> was reached.
expect() { # run, mark, bar|none
  local line got
  line="$(sed "/^== $2\$/q" "$WORK/$1/log" | grep '^\[frame\]' | tail -1)"
  got="$(sed -nE 's/^\[frame\] [0-9]+x([0-9]+) [0-9]+x([0-9]+)$/\1 \2/p' <<< "$line" | awk '{print $1 - $2}')"
  if ! grep -q "^== $2\$" "$WORK/$1/log" || [ -z "$got" ] ||
    { [ "$3" = none ] && [ "$got" -ne 0 ]; } || { [ "$3" = bar ] && [ "$got" -lt 32 ]; }; then
    echo "FAIL $1/$2: expected $3, got ${line:-no frame}"; FAILED=1
  else
    echo "ok   $1/$2: $3 ($line)"
  fi
}
expect phone undocked none
expect phone docked bar
expect phone undocked-again none
expect desktop undocked bar
expect desktop docked bar
expect desktop undocked-again bar

if [ "$FAILED" -eq 0 ] && [ -z "${KEEP:-}" ]; then rm -rf "$WORK"; echo PASS; else echo "work dir $WORK"; fi
exit "$FAILED"
