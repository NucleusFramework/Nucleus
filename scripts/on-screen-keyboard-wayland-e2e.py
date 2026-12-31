#!/usr/bin/python3
"""E2E of the on-screen keyboard and the surrounding text on native Wayland (#1133).

Boots a nested `gnome-shell --headless` with settings of its own, runs
`OnScreenKeyboardE2EMainKt` in it, and drives both with real touches from
`org.gnome.Mutter.RemoteDesktop`: taps in the fields, taps on the keys GNOME's
keyboard shows. What an input method does is played through the Shell's own
`Main.inputMethod`, the object its IBus signals end in.

Each check prints PASS/FAIL; the exit code is the number of failures.

Prerequisites: `./gradlew :nucleus-application:contextMenuE2EClasspath` (the
test classpath, shared with context-menu-wayland-e2e.py), GNOME Shell with
--headless, python3-gi, Pillow. `NUCLEUS_E2E_CLASSPATH_FILE` runs another build.
"""
import importlib.util
import json
import os
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
WORK = tempfile.mkdtemp(prefix="nucleus-osk-e2e-")
# The nested Shell and its ibus-daemon must not touch the user's settings.
os.environ["GSETTINGS_BACKEND"] = "memory"
for name in ("CONFIG", "CACHE", "DATA", "STATE"):
    os.environ[f"XDG_{name}_HOME"] = os.path.join(WORK, name.lower())
    os.makedirs(os.environ[f"XDG_{name}_HOME"])
for name in ("GTK_IM_MODULE", "XMODIFIERS", "QT_IM_MODULE"):
    os.environ.pop(name, None)

spec = importlib.util.spec_from_file_location("cm", os.path.join(HERE, "context-menu-wayland-e2e.py"))
cm = importlib.util.module_from_spec(spec)
spec.loader.exec_module(cm)
cm.WAYLAND_NAME = f"nucleus-osk-e2e-{os.getpid()}"
GLib = cm.GLib

CLASSPATH_FILE = os.environ.get("NUCLEUS_E2E_CLASSPATH_FILE", cm.CLASSPATH_FILE)
MAIN_CLASS = "dev.nucleusframework.application.osk.OnScreenKeyboardE2EMainKt"
TITLE = "osk-e2e"
# Where the fixture puts things, relative to its window.
VALUE, STATE, PASSWORD = (300, 80), (300, 140), (300, 200)
AREA_BOTTOM, BUTTON, NOWHERE = (300, 385), (550, 80), (750, 300)

FIND_KEY = """
(() => {
  const walk = a => {
    if (!a.visible) return null;
    if (a.icon_name === %(q)s || a.child?.icon_name === %(q)s || a.label === %(q)s) return a;
    for (const c of a.get_children()) { const r = walk(c); if (r) return r; }
    return null;
  };
  const a = walk(Main.layoutManager.keyboardBox);
  if (!a) return 'null';
  const [x, y] = a.get_transformed_position(); const [w, h] = a.get_transformed_size();
  return JSON.stringify([x + w / 2, y + h / 2]);
})()
"""


class App:
    def __init__(self, bus_address):
        env = dict(os.environ, WAYLAND_DISPLAY=cm.WAYLAND_NAME, GDK_BACKEND="wayland",
                   DBUS_SESSION_BUS_ADDRESS=bus_address, WAYLAND_DEBUG="client")
        env.pop("DISPLAY", None)
        self.values, self.lines, self.wire = {}, [], []
        self.proc = subprocess.Popen(
            [cm.JAVA, f"-XX:ErrorFile={WORK}/hs_err.log", "-cp", open(CLASSPATH_FILE).read().strip(), MAIN_CLASS],
            env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, cwd=WORK)
        threading.Thread(target=self._stdout, daemon=True).start()
        threading.Thread(target=self._stderr, daemon=True).start()

    def _stdout(self):
        for line in self.proc.stdout:
            line = line.rstrip("\n")
            self.lines.append(line)
            if line.startswith("[e2e] ") and "=" in line:
                field, value = line[6:].split("=", 1)
                self.values[field] = value

    def _stderr(self):
        with open(os.path.join(WORK, "app.err"), "w") as out:
            for line in self.proc.stderr:
                if "text_input_v3" in line:
                    self.wire.append(line.strip())
                elif "wl_" not in line and "xdg_" not in line:
                    out.write(line)
                    out.flush()

    def send(self, command):
        seen = self.lines.count(f"[e2e] done {command}")
        self.proc.stdin.write(command + "\n")
        self.proc.stdin.flush()
        wait(lambda: self.lines.count(f"[e2e] done {command}") > seen)
        time.sleep(0.25)

    def text(self, field):
        return self.values.get(field, "").rsplit("|", 1)[0]

    def alive(self):
        return self.proc.poll() is None


def wait(condition, timeout=3.0):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if condition():
            return True
        time.sleep(0.03)
    return bool(condition())


class Touch(cm.Pointer):
    def _notify(self, method, signature, *args):
        self.shell.call(self.rd, self.session, self.rd + ".Session", method, GLib.Variant(signature, args))

    def tap(self, x, y, hold=0.06):
        self._notify("NotifyTouchDown", "(sudd)", self.stream, 0, float(x), float(y))
        time.sleep(hold)
        self._notify("NotifyTouchUp", "(u)", 0)

    def drag(self, x, y, dy):
        self._notify("NotifyTouchDown", "(sudd)", self.stream, 0, float(x), float(y))
        for step in range(1, 11):
            time.sleep(0.02)
            self._notify("NotifyTouchMotion", "(sudd)", self.stream, 0, float(x), float(y + dy * step / 10))
        self._notify("NotifyTouchUp", "(u)", 0)


def run():
    shell_proc, bus, address = cm.start_shell()
    shell, report = cm.Shell(bus), cm.Report()
    app = None
    try:
        app = App(address)
        shell.find_window(TITLE)
        shell.eval("(() => { new imports.gi.Gio.Settings({schema_id: 'org.gnome.desktop.a11y.applications'})"
                   ".set_boolean('screen-keyboard-enabled', true); return 'ok'; })()")
        shell.move_window(TITLE, 300, 40)
        time.sleep(1)
        win, touch = shell.find_window(TITLE), Touch(shell)

        def tap(point):
            # The Shell slides a window up when its keyboard would cover it.
            now = shell.find_window(TITLE)
            touch.tap(now["x"] + point[0], now["y"] + point[1])

        def visible():
            return shell.eval("Main.keyboard.visible") is True

        def close():
            shell.eval("(() => { Main.keyboard.close(true); return 'ok'; })()")
            wait(lambda: not visible())
            time.sleep(1.1)  # past the double tap, and past what a tap may still open

        def key(name, hold=0.06):
            found = shell.eval(FIND_KEY % {"q": json.dumps(name)})
            if not found:
                return False
            touch.tap(*found, hold=hold)
            time.sleep(0.25)
            return True

        def backspace(hold=0.06):
            return key("osk-delete-symbolic", hold)

        def surrounding():
            return shell.eval("JSON.stringify(Main.inputMethod.getSurroundingText())")

        def ime(js):
            shell.eval(f"(() => {{ const im = Main.inputMethod; {js}; return 'ok'; }})()")

        def opens(name, point):
            tap(point)
            ok = wait(visible)
            report.check(name, ok, f"visible={ok}")
            time.sleep(0.6)

        def stays_closed(name, action):
            action()
            time.sleep(0.9)
            report.check(name, not visible(), f"visible={visible()}")

        def expect(name, field, text):
            ok = wait(lambda: app.text(field) == text) and app.alive()
            report.check(name, ok, f"{field}={app.text(field)!r} expected {text!r} alive={app.alive()}")

        # ── keyboard up on taps, and only on taps in a field ────────────────
        stays_closed("a tap outside of any field leaves it down", lambda: tap(NOWHERE))
        opens("a tap in a field opens it", VALUE)
        shell.screenshot(os.path.join(WORK, "open.png"))
        report.check("its keys are found", key("h") and key("i"), f"in {WORK}/open.png")
        expect("its keys type", "value", "hi")
        backspace()
        expect("its Backspace deletes", "value", "h")
        close()
        opens("a tap in the focused field opens it again", VALUE)
        close()
        stays_closed("a button on the line of the caret leaves it down", lambda: tap(BUTTON))
        report.check("the button got the tap", "[e2e] button" in app.lines, "")
        opens("a tap low in an empty text area opens it", AREA_BOTTOM)
        close()
        opens("a second tap low in the text area opens it again", AREA_BOTTOM)
        close()
        win = shell.find_window(TITLE)
        stays_closed("a drag in the text area leaves it down",
                     lambda: touch.drag(win["x"] + 300, win["y"] + 380, -90))
        stays_closed("a focus the app moves leaves it down", lambda: app.send("focus value"))

        # ── Backspace, against the text the field really has ────────────────
        opens("a tap opens it for the Backspace checks", VALUE)
        app.send("set value שלום 👍")
        report.check("the Shell reads the field", surrounding() == ["שלום 👍", 6, 6], f"{surrounding()}")
        backspace()
        expect("Backspace deletes a whole emoji", "value", "שלום ")
        app.send("set value hello world")
        app.send("selectAll value")
        backspace()
        expect("Backspace deletes the selection", "value", "")
        backspace()
        expect("Backspace in an empty field does nothing", "value", "")
        app.send("set value " + "x" * 60)
        backspace(hold=2.5)
        left = len(app.text("value"))
        report.check("a held Backspace keeps deleting", left <= 55 and app.alive(), f"{60 - left} deleted")
        settled = app.text("value")
        time.sleep(0.8)
        report.check("and stops when released", app.text("value") == settled, f"{len(settled)} left")

        # ── what IBus engines do ────────────────────────────────────────────
        tap(STATE)
        time.sleep(0.6)
        app.send("set state xin duo")
        ime("im.delete_surrounding(-3, 3); im.commit('dương')")
        expect("an engine replaces the word before the caret", "state", "xin dương")
        report.check("and reads the result", wait(lambda: surrounding() == ["xin dương", 9, 9]), f"{surrounding()}")
        ime("im.set_preedit_text('にほ', 2, 2, 0)")
        expect("a composition shows", "state", "xin dươngにほ")
        report.check("and is left out of the surrounding text", surrounding() == ["xin dương", 9, 9],
                     f"{surrounding()}")
        ime("im.set_preedit_text(null, 0, 0, 0); im.commit('日本')")
        expect("and is committed", "state", "xin dương日本")

        # ── password ────────────────────────────────────────────────────────
        tap(PASSWORD)
        time.sleep(0.6)
        app.send("set password s3cret")
        tap(PASSWORD)
        time.sleep(0.6)
        seen = surrounding()
        report.check("a password is hidden from the input method", seen[0] == "•" * 6, f"{seen}")
        ime(f"im.delete_surrounding(-1, 1)")
        report.check("and can be deleted", wait(lambda: len(app.text("password")) == 5), app.text("password"))
        report.check("a password never goes on the wire", not any("s3cr" in l for l in app.wire), "")

        # ── GTK never holds a NULL text: the crash ──────────────────────────
        # GTK sends no set_surrounding_text for a NULL one.
        bare = 0
        pending = None
        for line in app.wire:
            if ".enable(" in line:
                pending = False
            elif ".set_surrounding_text(" in line and pending is not None:
                pending = True
            elif ".commit(" in line and pending is not None:
                bare += not pending
                pending = None
        enables = sum(".enable(" in l for l in app.wire)
        report.check("every enable carries a surrounding text", enables > 0 and bare == 0,
                     f"{bare} of {enables} without")
        report.check("the app survived", app.alive() and not os.path.exists(f"{WORK}/hs_err.log"),
                     f"exit={app.proc.poll()}")
    finally:
        cm.log(f"artifacts in {WORK}")
        if app:
            app.proc.terminate()
        os.killpg(shell_proc.pid, signal.SIGTERM)
        try:
            shell_proc.wait(10)
        except subprocess.TimeoutExpired:
            os.killpg(shell_proc.pid, signal.SIGKILL)
        shutil.rmtree(cm.WORK, ignore_errors=True)
    print(f"failures={report.failures}", flush=True)
    return report.failures


if __name__ == "__main__":
    sys.exit(min(run(), 100))
