#!/usr/bin/env python3
"""Which edge pixels of a Tao window resize it, and which reach Compose.

Starts a private headless GNOME Shell (own bus, own Wayland socket, settings in
memory: the user's desktop is never touched), opens `LinuxResizeBandProbeMain`
in it on native Wayland or through XWayland, and walks the shell's virtual
pointer over the frame's edges, pressing and dragging at each offset.

Two layouts are possible. `ring`: a mouse resizes from GTK's shadow margin
outside the content only, and the content's edge pixels are its own. `band`:
nothing lies outside, the outer 5 px of the content resize. Every probe is
checked against the layout expected of the session; exit 1 if one differs.

Usage: linux-resize-band-e2e.py <classpath-file> <out-dir> [--part right|others|state]
           [--x11] [--dialog] [--tile] [--touch] [--scale N] [--theme T] [--desktop D]

<classpath-file> holds the test runtime classpath of :window-runtime. Needs
gnome-shell, dbus-run-session and gdbus; JAVA_HOME = JDK 25.
"""
import argparse, json, os, re, signal, subprocess, sys, time

ap = argparse.ArgumentParser()
ap.add_argument("classpath")
ap.add_argument("out")
ap.add_argument("--x11", action="store_true")
ap.add_argument("--dialog", action="store_true")
ap.add_argument("--tile", action="store_true")
ap.add_argument("--touch", action="store_true")
ap.add_argument("--part", choices=["all", "right", "others", "state"], default="all",
                help="sections are independent: run them in parallel")
ap.add_argument("--scale", type=int, default=1)
ap.add_argument("--theme")
ap.add_argument("--desktop", default="GNOME", help="XDG_CURRENT_DESKTOP the app sees")
a = ap.parse_args()
os.makedirs(a.out, exist_ok=True)
JAVA = os.environ.get("JAVA_HOME", "/usr/lib/jvm/java-25-openjdk-amd64") + "/bin/java"
sock = f"nucleus-band-{os.getpid()}"
run = os.environ["XDG_RUNTIME_DIR"]

env = {k: v for k, v in os.environ.items() if k not in ("DISPLAY", "WAYLAND_DISPLAY", "DBUS_SESSION_BUS_ADDRESS")}
env.update(GSETTINGS_BACKEND="memory", NO_AT_BRIDGE="1", XDG_CURRENT_DESKTOP="GNOME")
shell = subprocess.Popen(
    ["dbus-run-session", "--", "bash", "-c",
     f'echo "$DBUS_SESSION_BUS_ADDRESS" > "{a.out}/bus"; exec gnome-shell --headless --unsafe-mode --mode=user '
     f'--virtual-monitor {1600 * a.scale}x{1000 * a.scale} --wayland-display={sock}'],
    env=env, stdout=open(f"{a.out}/shell.log", "w"), stderr=subprocess.STDOUT, start_new_session=True)
app = None
# A tile's shadow is only trusted on GNOME: elsewhere the compositor may cut it.
ring = not a.x11 and not (a.tile and a.desktop != "GNOME")
failures = []


def check(name, got, want, detail=""):
    ok = got == want
    if not ok:
        failures.append(name)
    print(f"  {'ok  ' if ok else 'FAIL'} {name:20s}: {got:8s} {'' if ok else 'expected ' + want + ' '}{detail}")


def cleanup():
    # Whole process groups (each started its own): the shell outlives its
    # dbus-run-session, and a JVM that lost its display can hang on exit.
    for sig in (signal.SIGTERM, signal.SIGKILL):
        for p in (app, shell):
            if p:
                try:
                    os.killpg(p.pid, sig)
                except ProcessLookupError:
                    pass
        time.sleep(1)


def wait(cond, secs=30, step=0.1):
    end = time.time() + secs
    while time.time() < end:
        try:
            v = cond()
            if v:
                return v
        except Exception:
            pass
        time.sleep(step)
    return None


try:
    wait(lambda: os.path.getsize(f"{a.out}/bus") > 0 and os.path.exists(f"{run}/{sock}"))
    bus = open(f"{a.out}/bus").read().strip()

    def js(code):
        r = subprocess.run(["gdbus", "call", "--address", bus, "--dest", "org.gnome.Shell", "--object-path",
                            "/org/gnome/Shell", "--method", "org.gnome.Shell.Eval",
                            f"JSON.stringify((() => {{ {code} }})() ?? null)"], capture_output=True, text=True)
        m = re.match(r"^\((true|false), (['\"])(.*)\2\)\s*$", r.stdout, re.S)
        if not m or m.group(1) != "true":
            raise RuntimeError(r.stdout + r.stderr)
        s = m.group(3).encode().decode("unicode_escape")
        v = json.loads(s)
        return json.loads(v) if isinstance(v, str) else v

    wait(lambda: js("return 1") == 1)
    wait(lambda: js("if (Main.layoutManager._startingUp) return false; Main.overview.hide(); "
                    "return !(Main.overview.visible || Main.overview.animationInProgress)"))
    if a.scale > 1:
        # Virtual monitors come up at scale 1: ask Mutter for the scale.
        st = subprocess.run(["gdbus", "call", "--address", bus, "--dest", "org.gnome.Mutter.DisplayConfig", "--object-path",
                             "/org/gnome/Mutter/DisplayConfig", "--method", "org.gnome.Mutter.DisplayConfig.GetCurrentState"],
                            capture_output=True, text=True).stdout
        serial = re.match(r"\(uint32 (\d+)", st).group(1)
        conn = re.search(r"\(\('([^']+)'", st).group(1)
        mode = re.search(r"\[\('([^']+)', \d+, \d+", st).group(1)
        r = subprocess.run(["gdbus", "call", "--address", bus, "--dest", "org.gnome.Mutter.DisplayConfig", "--object-path",
                            "/org/gnome/Mutter/DisplayConfig", "--method", "org.gnome.Mutter.DisplayConfig.ApplyMonitorsConfig",
                            serial, "1", f"[(0, 0, {float(a.scale)}, 0, true, [('{conn}', '{mode}', {{}})])]", "{}"],
                           capture_output=True, text=True)
        print("scale:", (r.stderr or "applied").strip()[:200])
        time.sleep(1)
    P = ("const C = imports.gi.Clutter, G = imports.gi.GLib; const s = C.get_default_backend().get_default_seat();"
         "if (!global._p) global._p = s.create_virtual_device(C.InputDeviceType.POINTER_DEVICE);"
         "if (!global._t) global._t = s.create_virtual_device(C.InputDeviceType.TOUCHSCREEN_DEVICE);"
         "const p = global._p, q = global._t, t = () => G.get_monotonic_time();")
    move = lambda x, y: js(f"{P} p.notify_absolute_motion(t(), {x}, {y}); return 0")
    btn = lambda st: js(f"{P} p.notify_button(t(), 1, C.ButtonState.{st}); return 0")
    tdown = lambda x, y: js(f"{P} q.notify_touch_down(t(), 0, {x}, {y}); return 0")
    tmove = lambda x, y: js(f"{P} q.notify_touch_motion(t(), 0, {x}, {y}); return 0")
    tup = lambda: js(f"{P} q.notify_touch_up(t(), 0); return 0")
    title = "band-dialog" if a.dialog else "band-window"
    W = f"const w = global.get_window_actors().map(a => a.meta_window).find(w => w.get_title() === '{title}'); if (!w) return null;"

    def frame():
        return js(f"{W} const r = w.get_frame_rect(), b = w.get_buffer_rect(); "
                  "return {f: [r.x, r.y, r.width, r.height], b: [b.x, b.y, b.width, b.height], x11: w.get_client_type() === 1}")

    appenv = dict(env)
    appenv.update(DBUS_SESSION_BUS_ADDRESS=bus, WAYLAND_DISPLAY=sock,
                  DISPLAY=js("return imports.gi.GLib.getenv('DISPLAY') ?? ''"),
                  XAUTHORITY=js("return imports.gi.GLib.getenv('XAUTHORITY') ?? ''") or "")
    if a.theme:
        appenv["GTK_THEME"] = a.theme
    if a.x11:
        appenv["NUCLEUS_TAO_LINUX_RENDERER"] = "x11"
    appenv["XDG_CURRENT_DESKTOP"] = a.desktop
    for k in ("DESKTOP_SESSION", "XDG_SESSION_DESKTOP"):
        appenv.pop(k, None)
    cp = open(a.classpath).read().strip()
    applog = f"{a.out}/app.log"
    app = subprocess.Popen([JAVA, "--enable-native-access=ALL-UNNAMED", f"-Dnucleus.native.cacheDir={os.path.abspath(a.out)}/native", "-cp", cp,
                            "dev.nucleusframework.window.tao.headful.LinuxResizeBandProbeMain"]
                           + (["dialog"] if a.dialog else []),
                           env=appenv, stdout=open(applog, "w"), stderr=subprocess.STDOUT, start_new_session=True)
    if not wait(frame, 60):
        sys.exit("window never appeared; see " + applog)
    time.sleep(1)
    logs = lambda: [l[7:].strip() for l in open(applog, errors="replace") if l.startswith("[band] ")]

    def place(x=300, y=200, w=500, h=400):
        if frame()["f"] == [x, y, w, h]:
            return
        js(f"{W} if (w.maximized_horizontally || w.maximized_vertically) w.unmaximize(); "
           f"w.move_resize_frame(true, {x}, {y}, {w}, {h}); w.activate(global.get_current_time()); return 0")
        wait(lambda: frame()["f"] == [x, y, w, h], 3, 0.05)
        time.sleep(0.25)

    if a.tile:
        # Edge tiling as the user does it: the shell keybinding's own code path.
        js(f"{W} w.activate(global.get_current_time()); return 0")
        time.sleep(0.4)
        place()
        js(f"{W} w.tile ? w.tile(1) : 0; return 0") if js(f"{W} return typeof w.tile === 'function'") else None
        js(f"const C = imports.gi.Clutter, G = imports.gi.GLib; const k = C.get_default_backend().get_default_seat().create_virtual_device(C.InputDeviceType.KEYBOARD_DEVICE); global._k = k; const t = G.get_monotonic_time(); return 0")
        for key, st in (("Super_L", "PRESSED"), ("Left", "PRESSED"), ("Left", "RELEASED"), ("Super_L", "RELEASED")):
            js(f"const C = imports.gi.Clutter, G = imports.gi.GLib; global._k.notify_keyval(G.get_monotonic_time(), C.KEY_{key}, C.KeyState.{st}); return 0")
            time.sleep(0.05)
        time.sleep(1.2)
    else:
        place()
    # The very first motion of a new virtual device can be lost.
    for _ in range(30):
        move(100, 100)
        if js("return global.get_pointer().slice(0, 2)") == [100, 100]:
            break
        time.sleep(0.1)
    # The shell drops the first presses after start-up: click the content until
    # Compose sees one, or every probe below would read "nothing".
    def canary():
        n, r = len(logs()), frame()["f"]
        js("Main.overview.hide(); return 0")
        move(r[0] + 100, r[1] + 150); time.sleep(0.1); btn("PRESSED"); time.sleep(0.1); btn("RELEASED"); time.sleep(0.2)
        return any(" Press " in l for l in logs()[n:])

    if not wait(canary, 40, 0.3):
        sys.exit("no press ever reached Compose")
    g = frame()
    print("geometry", json.dumps(g), "shadow margins l,t,r,b =",
          [g["f"][0] - g["b"][0], g["f"][1] - g["b"][1],
           g["b"][0] + g["b"][2] - g["f"][0] - g["f"][2], g["b"][1] + g["b"][3] - g["f"][1] - g["f"][3]])

    def probe(px, py, dx, dy, touch=False):
        """Press at (px, py), drag by (dx, dy), release; what happened?"""
        if not a.tile:
            place()
        before = frame()["f"]
        n = len(logs())
        if touch:
            tdown(px, py); time.sleep(0.12)
            for i in range(1, 5):
                tmove(px + dx * i / 4, py + dy * i / 4); time.sleep(0.04)
            tup()
        else:
            move(px - 60 if dx else px, py - 60 if dy else py); time.sleep(0.04)
            move(px, py); time.sleep(0.08)
            btn("PRESSED"); time.sleep(0.12)
            for i in range(1, 5):
                move(px + dx * i / 4, py + dy * i / 4); time.sleep(0.05)
            btn("RELEASED")
        time.sleep(0.3)
        after = frame()["f"]
        new = logs()[n:]
        d = [after[i] - before[i] for i in range(4)]
        press = [l for l in new if " Press " in l]
        scrolled = any(" scroll " in l for l in new)
        what = "RESIZE" if d[2] or d[3] else ("MOVE" if d[0] or d[1] else ("compose" if press else "nothing"))
        return what, d, scrolled, (press[0] if press else "")

    fx, fy, fw, fh = g["f"]
    midy = fy + fh // 2
    print("expected layout:", "ring" if ring else "band")
    if a.part in ("all", "right"):
        print("right edge; offset is px outside(+)/inside(-) the content edge; drag +40,+30")
        for o in [-17, -15, -6, -5, -1, 0, 4, 9, 14]:
            if a.tile:  # a tile keeps the width the last drag gave it
                fx, fy, fw, fh = frame()["f"]
            what, d, sc, pr = probe(fx + fw + o, fy + 40, 40, 30, a.touch)
            if a.touch:
                resizes = -16 <= o < (10 if not a.x11 else 0)
            else:
                # A distrusted tile still has GTK's ring here, beside its band.
                resizes = (0 if ring else -5) <= o < (0 if a.x11 else 10)
            # Past a flat frame there is no window; past the ring, no input shape.
            want = "RESIZE" if resizes else "compose" if o < 0 else "nothing"
            check(f"right {o:+d}", what, want, f"d={d} scrolled={sc} {pr}")
    if a.part in ("all", "others") and not a.tile and not a.touch:
        print("other edges and corners; which sides moved")
        for name, x, y, dx, dy, sides, where in [
            ("left 5 out", fx - 5, midy, -30, 0, "L", "ring"), ("left 2 in", fx + 2, midy, -30, 0, "L", "band"),
            ("top 5 out", fx + 200, fy - 5, 0, -30, "T", "ring"), ("top 2 in", fx + 200, fy + 2, 0, -30, "T", "band"),
            ("bottom 4 out", fx + 200, fy + fh + 4, 0, 30, "B", "ring"),
            ("bottom 2 in", fx + 200, fy + fh - 2, 0, 30, "B", "band"),
            ("SE 3 out", fx + fw + 3, fy + fh + 3, 30, 30, "RB", "ring"),
            ("SE cut corner", fx + fw - 2, fy + fh - 2, 30, 30, "RB", "both"),
            ("SE out, 19 up", fx + fw + 4, fy + fh - 19, 30, 30, "RB", "ring"),
            ("SE out, 25 up", fx + fw + 4, fy + fh - 25, 30, 30, "R", "ring"),
            ("NW 4 out", fx - 4, fy - 4, -30, -30, "LT", "ring"),
            ("NW cut corner", fx + 2, fy + 2, -30, -30, "LT", "both"),
        ]:
            what, d, sc, pr = probe(x, y, dx, dy)
            moved = "".join(k for k, v in (("L", d[0]), ("T", d[1]), ("R", d[0] + d[2]), ("B", d[1] + d[3])) if v)
            if where in ("both", "ring" if ring else "band"):
                want = sides
            else:
                want = "compose" if where == "band" else "nothing"
            check(name, moved or what, want, f"d={d} {pr}")
    if a.part in ("all", "state") and not a.tile:
        print("a maximized window has no resize edge, a restored one has its layout back")
        for step in ("maximize", "unmaximize"):
            js(f"{W} w.{step}(); return 0")
            time.sleep(1.2)
            r, n = frame()["f"], len(logs())
            move(r[0] + r[2] - 40, r[1] + 300); time.sleep(0.05); move(r[0] + r[2] - 1, r[1] + 300); time.sleep(0.1)
            btn("PRESSED"); time.sleep(0.1); btn("RELEASED"); time.sleep(0.2)
            pressed = "compose" if any(" Press " in l for l in logs()[n:]) else "nothing"
            check(f"{step}, -1", pressed, "compose" if ring or step == "maximize" else "nothing")
    print("errors:", [l for l in open(applog, errors='replace') if "CRITICAL" in l or "Exception" in l or "Gtk-WARN" in l][:5])
    print("FAILED: " + ", ".join(failures) if failures else "PASSED")
finally:
    cleanup()
sys.exit(1 if failures else 0)
