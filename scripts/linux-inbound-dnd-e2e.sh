#!/usr/bin/env bash
# Linux inbound drag-and-drop E2E on Wayland (#1027).
#
# Starts a private headless GNOME Shell (own session bus, own Wayland socket,
# settings in memory: the user's desktop is never touched), opens
# `LinuxInboundDndProbeMain` (a Tao window filled with a `dragAndDropTarget`)
# and `linux-inbound-dnd-source.py` (a GTK 3 drag source offering one type)
# inside it, and carries three drags from one to the other with the shell's
# Clutter virtual pointer. Real input: Mutter, wl_data_device, GDK, dnd.rs,
# Compose.
#
# Scenarios (each = 3 drags released over the target):
#   unreadable   only `application/x-example`: refused, and every session
#                must end on the source side (the bug: accepted, the drop never
#                finished, the source stuck mid-drag)
#   text         `text/plain;charset=utf-8`: three drops reach Compose
#   refuse-first text, Compose refuses the first session only: every later
#                drag must enter afresh and drop (the bug: no drag-leave after
#                a refusal, so the next drag got stale state and no data)
#
# Needs gnome-shell, dbus-run-session, gdbus, python3-gi (GTK 3) and JDK 25.
# Usage: scripts/linux-inbound-dnd-e2e.sh [scenario...]
# DND_E2E_CLASSPATH_PREFIX=<dir> puts <dir> first on the target's classpath, so
# a `nucleus/native/linux-x64/libnucleus_tao.so` there (another build of
# dnd.rs, e.g. the one before a fix) is the library that loads.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-25-openjdk-amd64}"
WORK="$(mktemp -d -t nucleus-dnd-e2e-XXXXXX)"
SCENARIOS=("$@")
[ ${#SCENARIOS[@]} -eq 0 ] && SCENARIOS=(unreadable text refuse-first)

for tool in gnome-shell dbus-run-session gdbus python3; do
  command -v "$tool" >/dev/null || { echo "SKIP: $tool not installed"; exit 0; }
done
python3 -c "import gi; gi.require_version('Gtk', '3.0')" 2>/dev/null || { echo "SKIP: python3-gi (GTK 3) missing"; exit 0; }

# ── Test classpath (compiles window-runtime and its tests, natives included) ──
cat > "$WORK/cp.init.gradle.kts" <<EOF
allprojects {
    if (path == ":window-runtime") {
        tasks.register("printDndE2eClasspath") {
            dependsOn("testClasses")
            val cp = project.extensions.getByType<SourceSetContainer>()["test"].runtimeClasspath
            doLast { file("$WORK/cp.txt").writeText(cp.asPath) }
        }
    }
}
EOF
echo "building window-runtime test classes…"
(cd "$ROOT" && JAVA_HOME="$JAVA_HOME" ./gradlew -q --no-configuration-cache \
  -I "$WORK/cp.init.gradle.kts" :window-runtime:printDndE2eClasspath) || { echo "FAIL: build"; exit 1; }

FAILED=0

run_scenario() { # scenario
  local scenario="$1" mime probe_mode="" dir="$WORK/$1"
  case "$scenario" in
    unreadable) mime="application/x-example" ;;
    text) mime="text/plain;charset=utf-8" ;;
    refuse-first) mime="text/plain;charset=utf-8"; probe_mode="refuse-first" ;;
    *) echo "unknown scenario $scenario"; return 1 ;;
  esac
  mkdir -p "$dir"
  local sock="nucleus-dnd-e2e-$$-$scenario"
  (
    export GSETTINGS_BACKEND=memory NO_AT_BRIDGE=1 XDG_CURRENT_DESKTOP=GNOME
    unset DISPLAY WAYLAND_DISPLAY DBUS_SESSION_BUS_ADDRESS
    exec dbus-run-session -- bash -c "echo \"\$DBUS_SESSION_BUS_ADDRESS\" > '$dir/bus'; exec gnome-shell --headless --unsafe-mode --mode=user --virtual-monitor 1600x1000 --wayland-display=$sock"
  ) > "$dir/shell.log" 2>&1 &
  local shell_pid=$! src_pid="" app_pid=""

  local i
  for i in $(seq 1 300); do [ -s "$dir/bus" ] && [ -e "$XDG_RUNTIME_DIR/$sock" ] && break; sleep 0.1; done
  local bus; bus="$(cat "$dir/bus")"
  ev() { gdbus call --address "$bus" --dest org.gnome.Shell --object-path /org/gnome/Shell --method org.gnome.Shell.Eval "$1"; }
  value() { ev "$1" | sed -E "s/^\(true, '\"?(.*)\"?'\)$/\1/; s/\"$//"; }
  for i in $(seq 1 300); do ev "1" 2>/dev/null | grep -q true && break; sleep 0.1; done
  # A fresh shell opens the Activities overview; it would take the first drag.
  for i in $(seq 1 100); do
    [ "$(value "Main.layoutManager._startingUp ? 'starting' : (Main.overview.hide(), String(Main.overview.visible || Main.overview.animationInProgress || Main.modalCount > 0))")" = "false" ] && break
    sleep 0.1
  done
  local P='const C = imports.gi.Clutter, G = imports.gi.GLib; if (!global._p) global._p = C.get_default_backend().get_default_seat().create_virtual_device(C.InputDeviceType.POINTER_DEVICE); const p = global._p, t = () => G.get_monotonic_time();'
  move() { ev "$P p.notify_absolute_motion(t(), $1, $2); 0" >/dev/null; }
  button() { ev "$P p.notify_button(t(), 1, C.ButtonState.$1); 0" >/dev/null; }
  place() { value "const w = global.get_window_actors().map(a => a.meta_window).find(w => w.get_title() === '$1'); if (w) { w.unmaximize(3); w.move_frame(true, $2, $3); } String(!!w)"; }

  (
    # AWT (the synthetic drop events) needs the shell's XWayland display, as in a real session.
    DISPLAY="$(value "imports.gi.GLib.getenv('DISPLAY') ?? ''")"
    XAUTHORITY="$(value "imports.gi.GLib.getenv('XAUTHORITY') ?? ''")"
    export DISPLAY XAUTHORITY WAYLAND_DISPLAY="$sock" GDK_BACKEND=wayland DBUS_SESSION_BUS_ADDRESS="$bus"
    exec "$JAVA_HOME/bin/java" -cp "${DND_E2E_CLASSPATH_PREFIX:+$DND_E2E_CLASSPATH_PREFIX:}$(cat "$WORK/cp.txt")" \
      dev.nucleusframework.window.tao.headful.LinuxInboundDndProbeMain $probe_mode
  ) > "$dir/app.log" 2>&1 &
  app_pid=$!
  WAYLAND_DISPLAY="$sock" GDK_BACKEND=wayland DBUS_SESSION_BUS_ADDRESS="$bus" \
    python3 "$ROOT/scripts/linux-inbound-dnd-source.py" "$mime" > "$dir/src.log" 2>&1 &
  src_pid=$!

  for i in $(seq 1 300); do
    [ "$(place nucleus-dnd-source 50 100)" = "true" ] && [ "$(place nucleus-dnd-target 700 100)" = "true" ] && break
    sleep 0.1
  done
  # Mutter places a window again once its first frame lands: wait for both to
  # settle, then place them for good.
  sleep 3
  place nucleus-dnd-source 50 100 >/dev/null
  place nucleus-dnd-target 700 100 >/dev/null
  sleep 1
  echo "  windows: $(value "global.get_window_actors().map(a => { const w = a.meta_window, r = w.get_frame_rect(); return w.get_title() + ' ' + [r.x, r.y, r.width, r.height]; }).join(' / ')")"

  local n
  for n in 1 2 3; do
    # A motion sent right after the virtual device appears can be lost: wait
    # until the shell reports the pointer on the source.
    for i in $(seq 1 50); do
      move 200 250; sleep 0.1
      [ "$(value "Main.overview.hide(); String(global.get_pointer().slice(0, 2))")" = "200,250" ] && break
    done
    sleep 0.2
    # The shell's first presses after start-up do not always reach the client;
    # such an attempt starts no drag on the source and is simply played again.
    local attempt before x
    for attempt in 1 2 3 4; do
      before=$(grep -c '^\[src\] drag-begin' "$dir/src.log")
      move 200 250; sleep 0.3
      button PRESSED; sleep 0.2
      for x in 220 260 320 400 500 600; do move "$x" 300; sleep 0.08; done
      move 950 300; sleep 0.1
      for x in 951 952 953 954 955; do move "$x" 300; sleep 0.1; done
      button RELEASED; sleep 2.5
      [ "$(grep -c '^\[src\] drag-begin' "$dir/src.log")" -gt "$before" ] && break
    done
  done
  sleep 1
  kill "$src_pid" "$app_pid" 2>/dev/null
  pkill -P "$shell_pid" 2>/dev/null
  kill "$shell_pid" 2>/dev/null
  sleep 1

  local begins ends drops starts should
  begins=$(grep -c '^\[src\] drag-begin' "$dir/src.log")
  ends=$(grep -c '^\[src\] drag-end' "$dir/src.log")
  drops=$(grep -c '^\[dnd\] drop text=x' "$dir/app.log")
  starts=$(grep -c '^\[dnd\] started' "$dir/app.log")
  should=$(grep -c '^\[dnd\] shouldStart' "$dir/app.log")
  local failures=()
  if [ "$begins" -ne 3 ]; then
    failures+=("harness: $begins drags started, expected 3")
  else
    case "$scenario" in
      unreadable)
        [ "$ends" -eq 3 ] || failures+=("$ends of 3 sessions ended on the source (stuck mid-drag)")
        [ "$starts" -eq 0 ] || failures+=("Compose started $starts sessions for a drag it cannot read")
        ;;
      text)
        [ "$ends" -eq 3 ] || failures+=("$ends of 3 sessions ended")
        [ "$drops" -eq 3 ] || failures+=("$drops of 3 drops reached Compose")
        ;;
      refuse-first)
        [ "$ends" -eq 3 ] || failures+=("$ends of 3 sessions ended")
        [ "$should" -eq 3 ] || failures+=("Compose was asked $should times, expected once per drag (3)")
        [ "$drops" -eq 2 ] || failures+=("$drops of the 2 accepted drops reached Compose")
        ;;
    esac
  fi
  local counts="begins=$begins ends=$ends shouldStart=$should started=$starts drops=$drops"
  if [ ${#failures[@]} -eq 0 ]; then
    echo "$scenario: ok ($counts)"
  else
    FAILED=1
    echo "$scenario: FAIL ($counts)"
    printf '  - %s\n' "${failures[@]}"
    echo "  logs: $dir"
  fi
}

for s in "${SCENARIOS[@]}"; do run_scenario "$s"; done
if [ "$FAILED" -eq 0 ]; then rm -rf "$WORK"; echo "PASS"; else echo "FAILED (work dir $WORK)"; fi
exit "$FAILED"
