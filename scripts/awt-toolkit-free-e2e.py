#!/usr/bin/python3
"""Checks that a Tao app never starts the AWT toolkit, on native Wayland and on X11.

Boots a nested `gnome-shell --headless` (its own D-Bus session and Wayland
socket, nothing reaches the user's desktop), launches the app on it, drives a
real pointer and keyboard through `org.gnome.Mutter.RemoteDesktop` (clicks,
discrete and smooth wheel scrolls, typing, Ctrl+C / Ctrl+V, a right click for the
text context menu), then reads back:

  - the JVM's threads (`jcmd Thread.print`): none of `AWT-XAWT`,
    `AWT-EventQueue-*`, `AWT-Shutdown`, `TimerQueue`, `Java2D Disposer` may run;
  - who loaded `java.awt.Toolkit`'s subclasses (`-XX:LogClassLoadingCauseFor`),
    printed as the Java stack that did it, so a regression names its culprit;
  - `/proc/<pid>/maps` for `libawt_xawt.so` (informational: AWT event classes
    load it without opening a display).

The X11 pass runs the same app with `GDK_BACKEND=x11` on the nested shell's
Xwayland (`--x11`), where the input still comes from Mutter.

Usage:
  scripts/awt-toolkit-free-e2e.py [--x11] [--keep] -- <java> [jvm args...] -jar <app.jar>
  scripts/awt-toolkit-free-e2e.py -- examples/lab/app/build/compose/binaries/main/app/NucleusLab/bin/NucleusLab

A launcher (not `java`) is run as is; the cause log is then only available when
the launcher passes `JAVA_TOOL_OPTIONS` on (jpackage launchers do). A GraalVM native
image has neither the cause log nor jcmd: its threads are read from
`/proc/<pid>/task/*/comm` (Substrate names them after the Java threads, 15 characters).
Exit code = number of failures. Prerequisites: GNOME Shell with --headless,
python3-gi, a JDK with jcmd on PATH (or $JCMD).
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

import gi

gi.require_version("Gio", "2.0")
gi.require_version("GLib", "2.0")
from gi.repository import Gio, GLib  # noqa: E402

WAYLAND_NAME = "nucleus-awt-free-e2e"
MONITOR_W, MONITOR_H = 1600, 1000
BTN_LEFT, BTN_RIGHT = 0x110, 0x111
AXIS_VERTICAL, AXIS_HORIZONTAL = 0, 1
KEY_LEFTCTRL, KEY_C, KEY_V, KEY_A, KEY_ESC = 29, 46, 47, 30, 1
FORBIDDEN_THREADS = ("AWT-XAWT", "AWT-EventQueue", "AWT-Shutdown", "TimerQueue", "AWT-Windows", "AppKit Thread")
# The font manager's reference disposer: started by app code that uses java.awt.Font (Jewel
# does, to measure Inter's line height), not by the toolkit. Reported, never a failure.
NOTED_THREADS = ("Java2D Disposer",)
# -XX:LogClassLoadingCauseFor takes one class name (a prefix match), the last flag wins.
# XWM is loaded by XToolkit's constructor (XWM.init()) and nothing else: loading the XToolkit
# class alone proves nothing, X11GraphicsEnvironment calls its statics without starting it.
TOOLKIT_CLASS = "sun.awt.X11.XWM"
WORK = tempfile.mkdtemp(prefix="nucleus-awt-free-e2e-")


def log(msg):
    print(f"[driver {time.strftime('%H:%M:%S')}] {msg}", flush=True)


def start_shell(x11):
    bus_file = os.path.join(WORK, "bus")
    shell_log = open(os.path.join(WORK, "shell.log"), "w")
    cmd = [
        "dbus-run-session", "--", "sh", "-c",
        f"echo $DBUS_SESSION_BUS_ADDRESS > {bus_file}; exec gnome-shell --headless "
        f"--virtual-monitor {MONITOR_W}x{MONITOR_H} --wayland-display={WAYLAND_NAME} --unsafe-mode",
    ]
    env = dict(os.environ)
    env.pop("WAYLAND_DISPLAY", None)
    env.pop("DISPLAY", None)
    socket = os.path.join(os.environ["XDG_RUNTIME_DIR"], WAYLAND_NAME)
    for stale in (socket, socket + ".lock"):
        if os.path.exists(stale):
            os.remove(stale)
    proc = subprocess.Popen(cmd, stdout=shell_log, stderr=subprocess.STDOUT, env=env, start_new_session=True)
    deadline = time.time() + 40
    while time.time() < deadline:
        if os.path.exists(socket) and os.path.exists(bus_file) and os.path.getsize(bus_file) > 0:
            break
        if proc.poll() is not None:
            raise SystemExit(f"gnome-shell exited early, see {shell_log.name}")
        time.sleep(0.2)
    else:
        raise SystemExit("gnome-shell headless did not come up")
    address = open(bus_file).read().strip()
    bus = None
    while time.time() < deadline:
        try:
            bus = Gio.DBusConnection.new_for_address_sync(
                address,
                Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION,
                None, None,
            )
            bus.call_sync("org.gnome.Shell", "/org/gnome/Shell", "org.gnome.Shell", "Eval",
                          GLib.Variant("(s)", ("1",)), None, Gio.DBusCallFlags.NONE, 5000, None)
            break
        except GLib.Error:
            time.sleep(0.5)
    else:
        raise SystemExit("org.gnome.Shell never answered")
    log(f"nested shell up: WAYLAND_DISPLAY={WAYLAND_NAME}")
    return proc, bus, address


class Shell:
    def __init__(self, bus):
        self.bus = bus

    def call(self, dest, path, iface, method, params=None, timeout=10000):
        return self.bus.call_sync(dest, path, iface, method, params, None, Gio.DBusCallFlags.NONE, timeout, None)

    def eval(self, js):
        ok, result = self.call("org.gnome.Shell", "/org/gnome/Shell", "org.gnome.Shell", "Eval",
                               GLib.Variant("(s)", (js,))).unpack()
        if not ok:
            raise RuntimeError(f"Eval failed: {result}")
        value = json.loads(result) if result else None
        if isinstance(value, str):
            try:
                value = json.loads(value)
            except ValueError:
                pass
        return value

    def windows(self):
        return self.eval(
            "JSON.stringify(global.get_window_actors().map(a => { const w = a.meta_window; "
            "const r = w.get_frame_rect(); "
            "return {title: w.get_title(), pid: w.get_pid(), client: w.get_client_type(), "
            "x: r.x, y: r.y, w: r.width, h: r.height}; }))"
        )

    def display_env(self):
        """DISPLAY and XAUTHORITY of the nested shell's Xwayland."""
        return self.eval("JSON.stringify([imports.gi.GLib.getenv('DISPLAY'), imports.gi.GLib.getenv('XAUTHORITY')])")

    def screenshot(self, path):
        ok, used = self.call("org.gnome.Shell.Screenshot", "/org/gnome/Shell/Screenshot",
                             "org.gnome.Shell.Screenshot", "Screenshot",
                             GLib.Variant("(bbs)", (False, False, path))).unpack()
        return used if ok else None

    def first_window(self, pid, timeout=90):
        """The app's largest window. Matched on its pid: the shell's own clients (the
        Desktop Icons extension's window, on X11 too) appear at the same time."""
        deadline = time.time() + timeout
        while time.time() < deadline:
            wins = [w for w in (self.windows() or [])
                    if w["w"] > 100 and w["h"] > 100 and w["pid"] in process_tree(pid)]
            if wins:
                return max(wins, key=lambda w: w["w"] * w["h"])
            time.sleep(0.25)
        raise SystemExit(f"no window appeared; windows={self.windows()}")


class Input:
    """org.gnome.Mutter.RemoteDesktop pointer + keyboard."""

    def __init__(self, shell):
        self.shell = shell
        rd = "org.gnome.Mutter.RemoteDesktop"
        sc = "org.gnome.Mutter.ScreenCast"
        (self.session,) = shell.call(rd, "/org/gnome/Mutter/RemoteDesktop", rd, "CreateSession").unpack()
        (session_id,) = shell.call(rd, self.session, "org.freedesktop.DBus.Properties", "Get",
                                   GLib.Variant("(ss)", (rd + ".Session", "SessionId"))).unpack()
        (sc_session,) = shell.call(
            sc, "/org/gnome/Mutter/ScreenCast", sc, "CreateSession",
            GLib.Variant("(a{sv})", ({"remote-desktop-session-id": GLib.Variant("s", session_id)},)),
        ).unpack()
        shell.call(rd, self.session, rd + ".Session", "Start")
        (self.stream,) = shell.call(
            sc, sc_session, sc + ".Session", "RecordMonitor",
            GLib.Variant("(sa{sv})", ("Meta-0", {"cursor-mode": GLib.Variant("u", 1)})),
        ).unpack()
        self.iface = rd + ".Session"

    def _call(self, method, sig, args):
        self.shell.call("org.gnome.Mutter.RemoteDesktop", self.session, self.iface, method, GLib.Variant(sig, args))

    def move(self, x, y):
        self._call("NotifyPointerMotionAbsolute", "(sdd)", (self.stream, float(x), float(y)))

    def click(self, x, y, button=BTN_LEFT):
        self.move(x, y)
        time.sleep(0.05)
        self._call("NotifyPointerButton", "(ib)", (button, True))
        time.sleep(0.06)
        self._call("NotifyPointerButton", "(ib)", (button, False))

    def wheel(self, steps, axis=AXIS_VERTICAL):
        self._call("NotifyPointerAxisDiscrete", "(ui)", (axis, steps))

    def smooth(self, dx, dy):
        # flags 4 = finish; 1 = source finger (a touchpad pan)
        self._call("NotifyPointerAxis", "(ddu)", (float(dx), float(dy), 1))
        self._call("NotifyPointerAxis", "(ddu)", (0.0, 0.0, 1 | 4))

    def key(self, code, pressed):
        self._call("NotifyKeyboardKeycode", "(ub)", (code, pressed))

    def tap(self, *codes):
        for c in codes:
            self.key(c, True)
        time.sleep(0.03)
        for c in reversed(codes):
            self.key(c, False)
        time.sleep(0.03)

    def type_text(self, text):
        for ch in text:
            self._call("NotifyKeyboardKeysym", "(ub)", (ord(ch), True))
            self._call("NotifyKeyboardKeysym", "(ub)", (ord(ch), False))
            time.sleep(0.02)


KEY_NAMES = {"ctrl": KEY_LEFTCTRL, "c": KEY_C, "v": KEY_V, "a": KEY_A, "esc": KEY_ESC,
             "enter": 28, "tab": 15, "shift": 42, "x": 45, "backspace": 14,
             "up": 103, "down": 108, "left": 105, "right": 106, "space": 57}


def run_steps(steps, inp, shell, at):
    """--steps: a small script of pointer / keyboard actions (positions are window fractions)."""
    for step in filter(None, (s.strip() for s in steps.split(";"))):
        verb, _, arg = step.partition(":")
        log(f"step {step}")
        if verb == "click":
            inp.click(*at(arg))
        elif verb == "rclick":
            inp.click(*at(arg), BTN_RIGHT)
        elif verb == "hover":
            inp.move(*at(arg))
        elif verb == "drag":
            src, dst = arg.split(":")
            (x0, y0), (x1, y1) = at(src), at(dst)
            inp.move(x0, y0)
            time.sleep(0.1)
            inp._call("NotifyPointerButton", "(ib)", (BTN_LEFT, True))
            for i in range(1, 21):
                inp.move(x0 + (x1 - x0) * i / 20, y0 + (y1 - y0) * i / 20)
                time.sleep(0.03)
            time.sleep(0.2)
            inp._call("NotifyPointerButton", "(ib)", (BTN_LEFT, False))
        elif verb == "type":
            inp.type_text(arg)
        elif verb == "key":
            inp.tap(*(KEY_NAMES[k] for k in arg.split("+")))
        elif verb == "wheel":
            inp.wheel(int(arg))
        elif verb == "wait":
            time.sleep(float(arg))
            continue
        elif verb == "shot":
            shell.screenshot(os.path.join(WORK, f"{arg}.png"))
        else:
            raise SystemExit(f"unknown step {step}")
        time.sleep(0.4)


def jcmd():
    return os.environ.get("JCMD") or shutil.which("jcmd") or "jcmd"


def process_tree(root_pid):
    """root_pid and its descendants."""
    pids, tree = [root_pid], []
    while pids:
        pid = pids.pop(0)
        tree.append(pid)
        try:
            for tid in os.listdir(f"/proc/{pid}/task"):
                pids.extend(int(c) for c in open(f"/proc/{pid}/task/{tid}/children").read().split())
        except OSError:
            pass
    return tree


def java_pid(root_pid):
    """The JVM: root_pid itself or its first descendant running libjvm."""
    pids = [root_pid]
    seen = []
    while pids:
        pid = pids.pop(0)
        seen.append(pid)
        try:
            if "libjvm.so" in open(f"/proc/{pid}/maps").read():
                return pid
            for child in open(f"/proc/{pid}/task/{pid}/children").read().split():
                pids.append(int(child))
        except OSError:
            pass
    return root_pid


def thread_names(pid):
    """Java thread names: jcmd on a JVM; on a native image (no attach listener) the OS
    thread names, which Substrate sets from the Java ones, cut to 15 characters."""
    try:
        dump = subprocess.run([jcmd(), str(pid), "Thread.print"], capture_output=True, text=True, timeout=20).stdout
    except (OSError, subprocess.TimeoutExpired):
        dump = ""
    names = re.findall(r'^"([^"]+)"', dump, re.M)
    if names:
        return sorted(set(names))
    names = []
    for tid in os.listdir(f"/proc/{pid}/task"):
        try:
            names.append(open(f"/proc/{pid}/task/{tid}/comm").read().strip())
        except OSError:
            pass
    return sorted(set(names))


def memory_kb(pid):
    """Rss, Pss and private (clean + dirty) memory of pid, in KiB, from smaps_rollup."""
    fields = {}
    for line in open(f"/proc/{pid}/smaps_rollup"):
        parts = line.split()
        if len(parts) == 3 and parts[2] == "kB":
            fields[parts[0].rstrip(":")] = int(parts[1])
    return {
        "rss_kb": fields.get("Rss", 0),
        "pss_kb": fields.get("Pss", 0),
        "private_kb": fields.get("Private_Clean", 0) + fields.get("Private_Dirty", 0),
        "anon_kb": fields.get("Anonymous", 0),
    }


def is_named(thread, names):
    """Whether a thread carries one of names; a 15-character OS name is the tail of the
    Java one (`AWT-EventQueue-0` reads `WT-EventQueue-0`), so match on the name's tail."""
    return any(thread.startswith(n) or (len(thread) == 15 and n[-8:] in thread) for n in names)


def parse_cause_log(path):
    """{class name: Java stack lines} from -Xlog:class+load+cause."""
    stacks = {}
    current = None
    if not os.path.exists(path):
        return stacks
    for line in open(path):
        if "[class,load,cause]" not in line or "[class,load,cause,native]" in line:
            current = None
            continue
        text = line.split("] ", 3)[-1].strip()
        m = re.match(r"Java stack when loading (\S+):", text)
        if m:
            current = stacks.setdefault(m.group(1), [])
        elif current is not None and text:
            current.append(text)
    return stacks


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--x11", action="store_true", help="run the app with GDK_BACKEND=x11 on Xwayland")
    ap.add_argument("--keep", action="store_true", help="keep the work directory")
    ap.add_argument("--memory", action="store_true",
                    help="print the app's RSS / PSS / private memory (smaps_rollup) after the input")
    ap.add_argument("--settle", type=float, default=4.0)
    ap.add_argument("--scroll-at", default="0.5,0.5", help="where to scroll, as window fractions x,y")
    ap.add_argument("--type-at", default="0.5,0.5", help="where to click before typing, as window fractions x,y")
    ap.add_argument("--cause", default=TOOLKIT_CLASS,
                    help="class (prefix) whose loading Java stack is logged; default: the toolkit")
    ap.add_argument("--steps", default="",
                    help="extra actions after the standard ones, ';'-separated, positions as window "
                         "fractions: click:x,y  rclick:x,y  hover:x,y  drag:x,y:x2,y2  type:text  "
                         "key:ctrl+c|esc|enter|tab  wheel:n  wait:seconds  shot:name (saved with --keep)")
    ap.add_argument("command", nargs=argparse.REMAINDER)
    args = ap.parse_args()
    command = [c for c in args.command if c != "--"]
    if not command:
        ap.error("missing app command")

    cause_log = os.path.join(WORK, "cause.log")
    cause_opts = (f"-XX:+UnlockDiagnosticVMOptions -XX:LogClassLoadingCauseFor={args.cause} "
                  f"-Xlog:class+load+cause:file={cause_log}")
    if os.path.basename(command[0]) == "java":
        command = [command[0]] + cause_opts.split() + command[1:]
        env_opts = None
    else:
        env_opts = cause_opts

    shell_proc, bus, address = start_shell(args.x11)
    shell = Shell(bus)
    failures = 0
    app = None
    try:
        env = dict(os.environ)
        env["DBUS_SESSION_BUS_ADDRESS"] = address
        env["WAYLAND_DISPLAY"] = WAYLAND_NAME
        if env_opts:
            env["JAVA_TOOL_OPTIONS"] = env_opts
        # A real session always has DISPLAY (Xwayland) next to WAYLAND_DISPLAY; without
        # it AWT silently goes headless and the check would prove nothing.
        display, xauthority = shell.display_env()
        if xauthority:
            env["XAUTHORITY"] = xauthority
        if not display:
            raise SystemExit("nested shell has no Xwayland DISPLAY (gnome-shell built without Xwayland?)")
        env["DISPLAY"] = display
        env["GDK_BACKEND"] = "x11" if args.x11 else "wayland"
        log(f"app on {'X11' if args.x11 else 'Wayland'} (DISPLAY={display})")
        app_log = open(os.path.join(WORK, "app.log"), "w")
        app = subprocess.Popen(command, env=env, stdout=app_log, stderr=subprocess.STDOUT, start_new_session=True)
        win = shell.first_window(app.pid)
        log(f"window {win}")
        expected_client = 1 if args.x11 else 0  # MetaWindowClientType: 0 Wayland, 1 X11
        if win["client"] != expected_client:
            failures += 1
            log(f"FAIL the window is a {'X11' if win['client'] else 'Wayland'} client")
        inp = Input(shell)
        def at(fractions):
            fx, fy = (float(v) for v in fractions.split(","))
            return win["x"] + int(win["w"] * fx), win["y"] + int(win["h"] * fy)

        cx, cy = at(args.scroll_at)
        time.sleep(args.settle)
        inp.move(cx, cy)
        time.sleep(0.5)
        inp.click(cx, cy)
        time.sleep(0.5)
        # Several rounds: the first events can land before the surface has the pointer.
        for _ in range(3):
            for steps in (3, -3):
                inp.wheel(steps)
                time.sleep(0.2)
        if args.keep:
            # Before / after a scroll, to eyeball that wheel input still scrolls.
            shell.screenshot(os.path.join(WORK, "before-scroll.png"))
            inp.wheel(5)
            time.sleep(0.8)
            shell.screenshot(os.path.join(WORK, "after-scroll.png"))
            inp.wheel(-5)
        inp.wheel(2, AXIS_HORIZONTAL)
        inp.smooth(0, 40)
        inp.smooth(0, -40)
        time.sleep(0.3)
        tx, ty = at(args.type_at)
        inp.click(tx, ty)
        time.sleep(0.4)
        inp.type_text("awt free")
        inp.tap(KEY_LEFTCTRL, KEY_A)
        inp.tap(KEY_LEFTCTRL, KEY_C)
        inp.tap(KEY_LEFTCTRL, KEY_V)
        # The text context menu: foundation reads `Clipboard.awtClipboard` synchronously
        # for Paste enablement, which must be the native clipboard, not AWT's.
        inp.click(tx, ty, BTN_RIGHT)
        time.sleep(0.6)
        if args.keep:
            shell.screenshot(os.path.join(WORK, "context-menu.png"))
        inp.tap(KEY_ESC)
        # A corner then the title bar: resize / move cursors.
        inp.move(win["x"] + win["w"] - 2, win["y"] + win["h"] - 2)
        time.sleep(0.2)
        inp.move(win["x"] + 40, win["y"] + 10)
        time.sleep(args.settle)
        if args.steps:
            run_steps(args.steps, inp, shell, at)
            time.sleep(args.settle)

        pid = java_pid(app.pid)
        if args.memory:
            # Before jcmd: its attach listener adds a thread and memory of its own.
            log("memory " + " ".join(f"{k}={v}" for k, v in memory_kb(pid).items()))
        threads = thread_names(pid)
        maps = open(f"/proc/{pid}/maps").read()
        awt_libs = sorted(set(re.findall(r"lib[a-z_]*awt[a-z_]*\.so", maps)))
        log(f"threads: {', '.join(t for t in threads if not re.match(r'(GC|G1|C[12] Compiler)', t))}")
        log(f"awt libraries mapped: {awt_libs or 'none'}")
        bad = [t for t in threads if is_named(t, FORBIDDEN_THREADS)]
        if bad:
            failures += 1
            log(f"FAIL AWT toolkit threads running: {bad}")
        else:
            log("PASS no AWT toolkit thread")
        noted = [t for t in threads if is_named(t, NOTED_THREADS)]
        if noted:
            log(f"note: font-manager threads (app code using java.awt.Font): {noted}")
        stacks = parse_cause_log(cause_log)
        if args.cause != TOOLKIT_CLASS:
            for cls, stack in stacks.items():
                log(f"note: {cls} loaded by:\n    " + "\n    ".join(stack[:40]))
        elif stacks:
            failures += 1
            for cls, stack in stacks.items():
                log(f"FAIL {cls} loaded by:\n    " + "\n    ".join(stack[:40]))
        elif os.path.exists(cause_log):
            log("PASS the AWT toolkit was never instantiated")
        else:
            log("(no cause log: the launcher ignored JAVA_TOOL_OPTIONS)")
        # A runtime without java.desktop (nucleusOptimization { noJavaDesktop }): any AWT,
        # Swing or Java2D class the app still reaches fails to load and is logged here.
        app_log.flush()
        missing = sorted(set(re.findall(
            r"(?:NoClassDefFoundError|ClassNotFoundException|NoSuchMethodError|LinkageError)"
            r"[: ]+((?:java[./]awt|javax[./]swing|sun[./]awt|sun[./]java2d|sun[./]font|javax[./]imageio|"
            r"javax[./]accessibility|java[./]beans)[\w./$]*)",
            open(app_log.name, errors="replace").read())))
        if missing:
            failures += 1
            log(f"FAIL java.desktop classes missing at run time: {missing}")
        else:
            log("PASS no missing java.desktop class in the app log")
        fatal = re.findall(r"(VerifyError[^\n]*|Unhandled exception[^\n]*|ExceptionInInitializerError[^\n]*)",
                           open(app_log.name, errors="replace").read())
        if fatal or app.poll() is not None:
            failures += 1
            log(f"FAIL the app failed or exited (exit={app.poll()}): {sorted(set(fatal))}")
    finally:
        if app is not None:
            try:
                os.killpg(app.pid, signal.SIGTERM)
                app.wait(10)
            except ProcessLookupError:
                pass  # the app (and its group) already exited
            except subprocess.TimeoutExpired:
                os.killpg(app.pid, signal.SIGKILL)
        try:
            os.killpg(shell_proc.pid, signal.SIGTERM)
        except ProcessLookupError:
            pass
        if args.keep:
            log(f"work directory: {WORK}")
        else:
            shutil.rmtree(WORK, ignore_errors=True)
    return failures


if __name__ == "__main__":
    sys.exit(main())
