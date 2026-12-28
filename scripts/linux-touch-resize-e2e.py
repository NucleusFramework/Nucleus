#!/usr/bin/env python3
"""Touch on the edges of a Tao window, on Wayland: which edge it resizes.

GTK's client-side shadow leaves a 10 px grip ring around the window. Touches
there arrive on GTK's input-only border GdkWindows with coordinates local to
that strip, which touch.rs must translate (the bug: a finger on the right ring
resized the left edge).

Starts a private headless GNOME Shell (own session bus, own Wayland socket,
settings in memory: the user's desktop is never touched), opens
`LinuxTouchResizeProbeMain` in it and drives the shell's Clutter virtual
touchscreen. Real input: Mutter, wl_touch, GDK, touch.rs, Compose.

Checks, each PASS/FAIL (exit code 1 if any failed):
  edges, corners  a touch 0 / 4 / 9 px outside and 2 px inside every edge, and
                  outside / inside every corner, moves exactly the edges it is on
  content         touches in the content reach Compose where the finger is
  two fingers     both are reported where they are, and nothing resizes

The checks run in four groups at the same time, each in its own shell.

Needs gnome-shell, dbus-run-session, gdbus and JDK 25 (JAVA_HOME).
Usage: scripts/linux-touch-resize-e2e.py [--scale N]
TOUCH_E2E_CLASSPATH_PREFIX=<dir> puts <dir> first on the target's classpath, so
a `nucleus/native/linux-x64/libnucleus_tao.so` there (another build of touch.rs,
e.g. the one before a fix) is the library that loads.
"""
import argparse
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time

TITLE = "nucleus-touch-resize"
X, Y, W, H = 300, 200, 500, 400
DRAG = 30
GROUPS = ("horizontal", "vertical", "corners", "content")
TOLERANCE = 1

parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
parser.add_argument("--scale", type=int, default=1, help="integer monitor scale")
parser.add_argument("--group", choices=GROUPS, help="run one group only")
parser.add_argument("--classpath-file", help=argparse.SUPPRESS)
args = parser.parse_args()

for tool in ("gnome-shell", "dbus-run-session", "gdbus"):
    if not shutil.which(tool):
        print(f"SKIP: {tool} not installed")
        sys.exit(0)

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JAVA_HOME = os.environ.get("JAVA_HOME", "/usr/lib/jvm/java-25-openjdk-amd64")
work = tempfile.mkdtemp(prefix="nucleus-touch-e2e-")
runtime_dir = os.environ["XDG_RUNTIME_DIR"]
sock = f"nucleus-touch-e2e-{os.getpid()}"
procs = []
failed = 0


def spawn(cmd, env, log):
    # Own process group: the shell outlives its dbus-run-session, and a JVM
    # that lost its display can hang on exit.
    p = subprocess.Popen(cmd, env=env, stdout=open(f"{work}/{log}", "w"), stderr=subprocess.STDOUT,
                         start_new_session=True)
    procs.append(p)
    return p


def cleanup():
    for sig in (signal.SIGTERM, signal.SIGKILL):
        for p in reversed(procs):
            try:
                os.killpg(p.pid, sig)
            except ProcessLookupError:
                pass
        time.sleep(1)


def wait(cond, what, secs=30.0, step=0.05):
    end = time.time() + secs
    error = None
    while time.time() < end:
        try:
            value = cond()
            if value:
                return value
        except (OSError, RuntimeError, ValueError) as e:
            error = e
        time.sleep(step)
    raise RuntimeError(f"timed out waiting for {what} ({error}); logs in {work}")


def report(name, ok, detail):
    global failed
    failed += not ok
    print(f"{'PASS' if ok else 'FAIL'}  {name:28s} {detail}", flush=True)


def test_classpath():
    init = f"{work}/cp.init.gradle.kts"
    with open(init, "w") as f:
        f.write(f"""allprojects {{
    if (path == ":window-runtime") {{
        tasks.register("printTouchE2eClasspath") {{
            dependsOn("testClasses")
            val cp = project.extensions.getByType<SourceSetContainer>()["test"].runtimeClasspath
            doLast {{ file("{work}/cp.txt").writeText(cp.asPath) }}
        }}
    }}
}}
""")
    print("building window-runtime test classes…", flush=True)
    subprocess.run(["./gradlew", "-q", "--no-configuration-cache", "-I", init,
                    ":window-runtime:printTouchE2eClasspath"], cwd=ROOT, check=True)
    with open(f"{work}/cp.txt") as f:
        cp = f.read().strip()
    prefix = os.environ.get("TOUCH_E2E_CLASSPATH_PREFIX")
    return f"{prefix}:{cp}" if prefix else cp


def run_groups():
    """Builds once, then runs every group in a process (and a shell) of its own."""
    with open(f"{work}/classpath", "w") as f:
        f.write(test_classpath())
    children = [subprocess.Popen([sys.executable, os.path.abspath(__file__), "--scale", str(args.scale), "--group", g,
                                  "--classpath-file", f"{work}/classpath"], stdout=subprocess.PIPE,
                                 stderr=subprocess.STDOUT, text=True) for g in GROUPS]
    outputs = [c.communicate()[0] for c in children]
    print("".join(outputs), end="")
    return sum(c.returncode != 0 for c in children)


def main():
    if args.classpath_file:
        with open(args.classpath_file) as f:
            classpath = f.read()
    else:
        classpath = test_classpath()
    env = {k: v for k, v in os.environ.items()
           if k not in ("DISPLAY", "WAYLAND_DISPLAY", "DBUS_SESSION_BUS_ADDRESS")}
    env.update(GSETTINGS_BACKEND="memory", NO_AT_BRIDGE="1", XDG_CURRENT_DESKTOP="GNOME")
    monitor = f"{1600 * args.scale}x{1000 * args.scale}"
    spawn(["dbus-run-session", "--", "bash", "-c",
           f'echo "$DBUS_SESSION_BUS_ADDRESS" > "{work}/bus"; exec gnome-shell --headless --unsafe-mode '
           f'--mode=user --virtual-monitor {monitor} --wayland-display={sock}'], env, "shell.log")
    wait(lambda: os.path.getsize(f"{work}/bus") > 0 and os.path.exists(f"{runtime_dir}/{sock}"), "the shell")
    with open(f"{work}/bus") as f:
        bus = f.read().strip()

    def call(dest, path, method, *params):
        r = subprocess.run(["gdbus", "call", "--address", bus, "--dest", dest, "--object-path", path,
                            "--method", method, *params], capture_output=True, text=True)
        if r.returncode:
            raise RuntimeError(r.stderr.strip())
        return r.stdout

    def js(code):
        out = call("org.gnome.Shell", "/org/gnome/Shell", "org.gnome.Shell.Eval",
                   f"JSON.stringify((() => {{ {code} }})() ?? null)")
        m = re.match(r"^\((true|false), (['\"])(.*)\2\)\s*$", out, re.S)
        if not m or m.group(1) != "true":
            raise RuntimeError(out)
        value = json.loads(m.group(3).encode().decode("unicode_escape"))
        return json.loads(value) if isinstance(value, str) else value

    wait(lambda: js("if (Main.layoutManager._startingUp) return false; Main.overview.hide(); "
                    "return !(Main.overview.visible || Main.overview.animationInProgress)"), "the desktop")

    if args.scale > 1:  # virtual monitors come up at scale 1
        display = ("org.gnome.Mutter.DisplayConfig", "/org/gnome/Mutter/DisplayConfig")
        state = call(*display, "org.gnome.Mutter.DisplayConfig.GetCurrentState")
        serial = re.match(r"\(uint32 (\d+)", state).group(1)
        connector = re.search(r"\(\('([^']+)'", state).group(1)
        mode = re.search(r"\[\('([^']+)', \d+, \d+", state).group(1)
        call(*display, "org.gnome.Mutter.DisplayConfig.ApplyMonitorsConfig", serial, "1",
             f"[(0, 0, {float(args.scale)}, 0, true, [('{connector}', '{mode}', {{}})])]", "{}")
        time.sleep(1)

    touch_js = ("const C = imports.gi.Clutter, G = imports.gi.GLib; "
                "if (!global._touch) global._touch = C.get_default_backend().get_default_seat()"
                ".create_virtual_device(C.InputDeviceType.TOUCHSCREEN_DEVICE); "
                "const d = global._touch, t = G.get_monotonic_time(); ")
    down = lambda x, y, slot=0: js(f"{touch_js} d.notify_touch_down(t, {slot}, {x}, {y}); return 0")
    motion = lambda x, y, slot=0: js(f"{touch_js} d.notify_touch_motion(t, {slot}, {x}, {y}); return 0")
    up = lambda slot=0: js(f"{touch_js} d.notify_touch_up(t, {slot}); return 0")
    window = (f"const w = global.get_window_actors().map(a => a.meta_window)"
              f".find(w => w.get_title() === '{TITLE}'); if (!w) return null; ")

    def frame():
        return js(f"{window} const r = w.get_frame_rect(); return [r.x, r.y, r.width, r.height]")

    env.update(DBUS_SESSION_BUS_ADDRESS=bus, WAYLAND_DISPLAY=sock,
               DISPLAY=js("return imports.gi.GLib.getenv('DISPLAY') ?? ''"),
               XAUTHORITY=js("return imports.gi.GLib.getenv('XAUTHORITY') ?? ''") or "")
    spawn([f"{JAVA_HOME}/bin/java", "--enable-native-access=ALL-UNNAMED",
           f"-Dnucleus.native.cacheDir={work}/native", "-cp", classpath,
           "dev.nucleusframework.window.tao.headful.LinuxTouchResizeProbeMain"], env, "app.log")
    wait(frame, "the window", 60)

    def events():
        with open(f"{work}/app.log", errors="replace") as f:
            return [line[8:].split() for line in f if line.startswith("[touch] ")]

    def place():
        if frame() != [X, Y, W, H]:
            js(f"{window} w.move_resize_frame(true, {X}, {Y}, {W}, {H}); "
               "w.activate(global.get_current_time()); return 0")
            wait(lambda: frame() == [X, Y, W, H], "the window back in place", 5)
            time.sleep(0.25)  # the client catches up with the new size

    def gesture(x, y, dx, dy):
        """Touch (x, y) and drag by (dx, dy); returns the frame's change and the events Compose saw."""
        place()
        seen = len(events())
        down(x, y)
        time.sleep(0.12)
        for i in range(1, 5):
            motion(x + dx * i / 4, y + dy * i / 4)
            time.sleep(0.04)
        up()
        time.sleep(0.3)
        return [a - b for a, b in zip(frame(), (X, Y, W, H))], events()[seen:]

    # The shell drops the first input after start-up: tap until Compose sees one.
    def canary():
        js("Main.overview.hide(); return 0")
        return any(e[0] == "Press" for e in gesture(X + 200, Y + 200, 0, 0)[1])

    wait(canary, "a first touch in Compose", 40, 0.3)

    def near(actual, expected, tolerance=TOLERANCE):
        return all(abs(a - e) <= tolerance for a, e in zip(actual, expected))

    def edge(name, x, y, horizontal, vertical):
        """horizontal / vertical: -1 for the left / top edge, 1 for right / bottom, 0 for neither."""
        dx, dy = horizontal * DRAG, vertical * DRAG
        change, seen = gesture(x, y, dx, dy)
        want = [min(dx, 0), min(dy, 0), abs(dx), abs(dy)]
        ok = near(change, want) and not any(e[0] == "Press" for e in seen)
        report(name, ok, f"frame change {change}, expected {want}{', reached Compose' if seen else ''}")

    # Offsets of the touched pixel from the edge: the first one outside is 0.
    for out in (0, 4, 9, -3):
        where = f"{out} px outside" if out >= 0 else f"{-out - 1} px inside"
        if args.group == "horizontal":
            edge(f"left, {where}", X - 1 - out, Y + 200, -1, 0)
            edge(f"right, {where}", X + W + out, Y + 200, 1, 0)
        if args.group == "vertical":
            edge(f"top, {where}", X + 250, Y - 1 - out, 0, -1)
            edge(f"bottom, {where}", X + 250, Y + H + out, 0, 1)
    if args.group == "corners":
        for out in (3, -4):
            where = "outside" if out > 0 else "inside"
            left, right, top, bottom = X - 1 - out, X + W + out, Y - 1 - out, Y + H + out
            edge(f"top left, {where}", left, top, -1, -1)
            edge(f"top right, {where}", right, top, 1, -1)
            edge(f"bottom left, {where}", left, bottom, -1, 1)
            edge(f"bottom right, {where}", right, bottom, 1, 1)
    if args.group != "content":
        return

    def positions(event):
        return [tuple(float(v) / args.scale for v in p.split(",")) for p in event[2:]]

    for cx, cy in ((20, 200), (100, 150), (W - 20, H - 20)):
        change, seen = gesture(X + cx, Y + cy, -10, -10)
        press = next((e for e in seen if e[0] == "Press"), None)
        release = next((e for e in seen if e[0] == "Release"), None)
        ok = (not any(change) and press and release and press[1] == "Touch"
              and near(positions(press)[0], (cx, cy)) and near(positions(release)[0], (cx - 10, cy - 10)))
        report(f"content {cx},{cy}", bool(ok), f"press {press}, release {release}, frame change {change}")

    place()
    seen = len(events())
    down(X + 100, Y + 150, 0)
    time.sleep(0.1)
    down(X + 400, Y + 300, 1)
    time.sleep(0.1)
    up(1)
    up(0)
    time.sleep(0.3)
    both = next((positions(e) for e in events()[seen:] if e[0] == "Press" and len(e) == 4), None)
    ok = both and near(both[0], (100, 150)) and near(both[1], (400, 300)) and frame() == [X, Y, W, H]
    report("two fingers", bool(ok), f"pointers {both}, expected (100, 150) and (400, 300)")


if args.group:
    try:
        main()
    finally:
        cleanup()
else:
    failed = run_groups()
if failed:
    print(f"{failed} {'check' if args.group else 'group'}(s) failed; logs in {work}")
    sys.exit(1)
shutil.rmtree(work, ignore_errors=True)
if not args.group:
    print("all checks passed")
