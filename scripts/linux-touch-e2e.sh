#!/usr/bin/env bash
# Linux touchscreen E2E (#1110): one finger drag must reach Compose as one
# gesture, Press → Move… → Release, with no mouse event in between.
#
# Starts a private headless GNOME Shell per backend (own session bus, own
# Wayland socket and XWayland, settings in memory: the user's desktop is never
# touched), opens `LinuxTouchProbeMain` in it and drives it with the shell's
# Clutter virtual touchscreen and pointer. Real input: Mutter, XWayland, XI2,
# GDK, tao, touch.rs, Compose.
#
# Each backend (x11, wayland) plays, in one app session:
#   fresh        a drag while the mouse has never been over the window
#   after-mouse  a drag after the mouse hovered the window, then left it
#   two-fingers  a second finger down and up during a drag
#   mouse        the mouse still hovers, clicks and is seen as a mouse
#
# Needs gnome-shell, dbus-run-session, gdbus and JDK 25.
# Usage: scripts/linux-touch-e2e.sh [x11|wayland...]
# TOUCH_E2E_CLASSPATH_PREFIX=<dir> puts <dir> first on the app's classpath, so
# a `nucleus/native/linux-x64/libnucleus_tao.so` there (another build, e.g. the
# one before a fix) is the library that loads.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-25-openjdk-amd64}"
WORK="$(mktemp -d -t nucleus-touch-e2e-XXXXXX)"
BACKENDS=("$@")
[ ${#BACKENDS[@]} -eq 0 ] && BACKENDS=(x11 wayland)

for tool in gnome-shell dbus-run-session gdbus; do
  command -v "$tool" >/dev/null || { echo "SKIP: $tool not installed"; exit 0; }
done

# ── Test classpath (compiles window-runtime and its tests, natives included) ──
cat > "$WORK/cp.init.gradle.kts" <<INIT
allprojects {
    if (path == ":window-runtime") {
        tasks.register("printTouchE2eClasspath") {
            dependsOn("testClasses")
            val cp = project.extensions.getByType<SourceSetContainer>()["test"].runtimeClasspath
            doLast { file("$WORK/cp.txt").writeText(cp.asPath) }
        }
    }
}
INIT
echo "building window-runtime test classes…"
(cd "$ROOT" && JAVA_HOME="$JAVA_HOME" ./gradlew -q --no-configuration-cache \
  -I "$WORK/cp.init.gradle.kts" :window-runtime:printTouchE2eClasspath) || { echo "FAIL: build"; exit 1; }

FAILED=0

run_backend() { # x11|wayland
  local backend="$1" dir="$WORK/$1" i x
  mkdir -p "$dir"
  local sock="nucleus-touch-e2e-$$-$backend"
  (
    export GSETTINGS_BACKEND=memory NO_AT_BRIDGE=1 XDG_CURRENT_DESKTOP=GNOME
    unset DISPLAY WAYLAND_DISPLAY DBUS_SESSION_BUS_ADDRESS
    exec dbus-run-session -- bash -c "echo \"\$DBUS_SESSION_BUS_ADDRESS\" > '$dir/bus'; exec gnome-shell --headless --unsafe-mode --mode=user --virtual-monitor 1600x1000 --wayland-display=$sock"
  ) > "$dir/shell.log" 2>&1 &
  local shell_pid=$! app_pid=""

  for i in $(seq 1 300); do [ -s "$dir/bus" ] && [ -e "$XDG_RUNTIME_DIR/$sock" ] && break; sleep 0.1; done
  local bus; bus="$(cat "$dir/bus")"
  ev() { gdbus call --address "$bus" --dest org.gnome.Shell --object-path /org/gnome/Shell --method org.gnome.Shell.Eval "$1"; }
  value() { ev "$1" | sed -E "s/^\(true, '\"?(.*)\"?'\)$/\1/; s/\"$//"; }
  for i in $(seq 1 300); do ev "1" 2>/dev/null | grep -q true && break; sleep 0.1; done
  # A fresh shell opens the Activities overview, which would take every touch.
  desktop() {
    for i in $(seq 1 100); do
      [ "$(value "Main.layoutManager._startingUp ? 'starting' : (Main.overview.hide(), Main.welcomeDialog?.close(), String(Main.overview.visible || Main.overview.animationInProgress || Main.modalCount > 0))")" = "false" ] && return
      sleep 0.1
    done
    echo "  the shell never left the overview" >&2
  }
  desktop
  local P='const C = imports.gi.Clutter, G = imports.gi.GLib, s = C.get_default_backend().get_default_seat(); if (!global._p) { global._p = s.create_virtual_device(C.InputDeviceType.POINTER_DEVICE); global._t = s.create_virtual_device(C.InputDeviceType.TOUCHSCREEN_DEVICE); } const p = global._p, f = global._t, t = () => G.get_monotonic_time();'
  mouse() { ev "$P p.notify_absolute_motion(t(), $1, $2); 0" >/dev/null; }
  button() { ev "$P p.notify_button(t(), 1, C.ButtonState.$1); 0" >/dev/null; }
  down() { ev "$P f.notify_touch_down(t(), $1, $2, $3); 0" >/dev/null; }
  drag() { ev "$P f.notify_touch_motion(t(), $1, $2, $3); 0" >/dev/null; }
  up() { ev "$P f.notify_touch_up(t(), $1); 0" >/dev/null; }
  place() { value "const w = global.get_window_actors().map(a => a.meta_window).find(w => w.get_title() === 'nucleus-touch-target'); if (w) { w.unmaximize(3); w.move_frame(true, 700, 100); w.activate(0); } String(!!w)"; }
  mark() { sleep 0.5; echo "== $1" >> "$dir/app.log"; }

  (
    DISPLAY="$(value "imports.gi.GLib.getenv('DISPLAY') ?? ''")"
    XAUTHORITY="$(value "imports.gi.GLib.getenv('XAUTHORITY') ?? ''")"
    export DISPLAY XAUTHORITY WAYLAND_DISPLAY="$sock" GDK_BACKEND="$backend" DBUS_SESSION_BUS_ADDRESS="$bus"
    exec "$JAVA_HOME/bin/java" -cp "${TOUCH_E2E_CLASSPATH_PREFIX:+$TOUCH_E2E_CLASSPATH_PREFIX:}$(cat "$WORK/cp.txt")" \
      dev.nucleusframework.window.tao.headful.LinuxTouchProbeMain
  ) >> "$dir/app.log" 2>&1 &
  app_pid=$!

  for i in $(seq 1 300); do [ "$(place)" = "true" ] && break; sleep 0.1; done
  # Mutter places a window again once its first frame lands.
  sleep 3; place >/dev/null; sleep 1

  finger_drag() { down 0 900 300; sleep 0.1; for x in 901 910 930 960 1000; do drag 0 "$x" 310; sleep 0.05; done; up 0; }
  # Creates the virtual devices. The pointer starts at 0,0, on the hot corner
  # that opens the overview: park it away from the window, then close that.
  mouse 100 900; sleep 1; desktop; sleep 1
  mark fresh;       finger_drag; sleep 0.3; finger_drag
  mark hover;       mouse 850 250; sleep 0.1; mouse 860 260; sleep 0.2; mouse 100 900
  mark after-mouse; finger_drag
  mark two-fingers
  down 0 900 300; sleep 0.1; drag 0 910 310; sleep 0.05
  down 1 1000 350; sleep 0.1; drag 1 1010 360; sleep 0.05; drag 0 920 320; sleep 0.05
  up 1; sleep 0.05; drag 0 930 330; sleep 0.05; up 0
  mark mouse
  mouse 850 250; sleep 0.1; mouse 860 260; sleep 0.1; button PRESSED; sleep 0.1; button RELEASED
  mark end

  # The app goes first, while its display still answers: on X11, losing the
  # XWayland server during its shutdown leaves the JVM stuck for good.
  kill "$app_pid" 2>/dev/null
  for i in $(seq 1 50); do kill -0 "$app_pid" 2>/dev/null || break; sleep 0.1; done
  if kill -9 "$app_pid" 2>/dev/null; then echo "  $backend: the app ignored SIGTERM, killed" >&2; fi
  pkill -P "$shell_pid" 2>/dev/null
  kill "$shell_pid" 2>/dev/null
  sleep 1

  # The events of one section, as `Press Touch false>true` lines.
  section() { sed -n "/^== $1\$/,/^== /p" "$dir/app.log" | sed -nE 's/^\[touch\] ([A-Za-z]+ [A-Za-z]+) [0-9]+ ([a-z]+>[a-z]+) .*/\1 \2/p'; }
  local failures=() s want got
  for s in fresh:2 after-mouse:1 two-fingers:2; do
    want="${s#*:}"; s="${s%:*}"
    got=$(section "$s" | grep -c 'Touch false>true')
    [ "$got" -eq "$want" ] || failures+=("$s: $got touch presses, expected $want")
    got=$(section "$s" | grep -c 'Touch true>false')
    [ "$got" -eq "$want" ] || failures+=("$s: $got touch releases, expected $want")
    [ "$(section "$s" | grep -c 'Move Touch true>true')" -ge 3 ] || failures+=("$s: the drag did not move")
    got=$(section "$s" | grep -c 'Mouse')
    [ "$got" -eq 0 ] || failures+=("$s: $got mouse events during a touch")
  done
  section mouse | grep -q 'Mouse false>true' || failures+=("mouse: no press")
  section mouse | grep -q 'Mouse true>false' || failures+=("mouse: no release")
  if [ ${#failures[@]} -eq 0 ]; then
    echo "$backend: ok"
    return 0
  fi
  printf '%s\n' "$backend: FAIL" "${failures[@]/#/  - }" "  logs: $dir"
  return 1
}

# One private shell each, so the backends run side by side.
PIDS=()
for b in "${BACKENDS[@]}"; do run_backend "$b" & PIDS+=("$!"); done
for pid in "${PIDS[@]}"; do wait "$pid" || FAILED=1; done
if [ "$FAILED" -eq 0 ] && [ -z "${KEEP:-}" ]; then rm -rf "$WORK"; echo "PASS"; else echo "work dir $WORK"; fi
exit "$FAILED"
