#!/usr/bin/python3
"""E2E of nucleus.print on Linux: the real Print portal, GNOME's own dialog, a real CUPS.

Boots a nested `gnome-shell --headless` on a private bus and runtime directory, with
xdg-desktop-portal, its GNOME backend and a private cupsd whose one printer throws its paper away. examples/print-demo opens the dialog from its Tao window; the dialog is found and filled in
through AT-SPI, as a screen reader would. Nothing touches the user's session nor printers.

Scenarios (each prints PASS/FAIL, exit code is the number of failures):
  cancel    closing the dialog prints nothing: Canceled
  file      print to a file: six sheets, the wide page on a wide one
  ranges    pages 2, 3 and 5 of six
  reversed  the last page first, in a file the portal copies as it is
  printer   the document reaches the printer's queue, on its paper

Prerequisites: `./gradlew :examples:print-demo:writeE2eClasspath :examples:print-demo:classes`,
GNOME Shell with --headless (Ubuntu 26.04), python3-pyatspi, cups-daemon, poppler-utils.
`NUCLEUS_E2E_KEEP=1` keeps the working directory.
"""
import os
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JAVA = os.environ.get("NUCLEUS_E2E_JAVA", "/usr/lib/jvm/java-25-openjdk-amd64/bin/java")
PRINTER = "Nucleus_E2E"
TAB, ESCAPE, ALT = 0xFF09, 0xFF1B, 0xFFE9
SCENARIOS = ["cancel", "file", "ranges", "reversed", "printer"]


# ── the session, outside the private bus ─────────────────────────────────────

def outside():
    work = tempfile.mkdtemp(prefix="nucleus-print-e2e-")
    # Sockets have short paths
    runtime = tempfile.mkdtemp(prefix="np", dir=os.environ["XDG_RUNTIME_DIR"])
    env = dict(os.environ)
    for name in ("DISPLAY", "WAYLAND_DISPLAY", "DBUS_SESSION_BUS_ADDRESS", "XAUTHORITY"):
        env.pop(name, None)
    env.update(
        XDG_RUNTIME_DIR=runtime,
        XDG_CONFIG_HOME=f"{work}/config",
        XDG_DATA_HOME=f"{work}/data",
        XDG_CACHE_HOME=f"{work}/cache",
        XDG_CURRENT_DESKTOP="GNOME",
        XDG_SESSION_TYPE="wayland",
        WAYLAND_DISPLAY="nucleus-print",
        GSETTINGS_BACKEND="memory",
        LANG="C.UTF-8",
        LC_ALL="C.UTF-8",
        LANGUAGE="",
        CUPS_SERVER=f"{work}/cups.sock",
        NUCLEUS_PRINT_E2E_WORK=work,
        HOME=work,
    )
    for name in ("config", "data", "cache"):
        os.mkdir(f"{work}/{name}")
    inside_run = subprocess.Popen(
        ["dbus-run-session", "--", sys.executable, os.path.abspath(__file__), "--inside", *sys.argv[1:]],
        env=env, start_new_session=True, cwd=work,
    )
    try:
        return inside_run.wait(timeout=600)
    finally:
        try:
            os.killpg(inside_run.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        shutil.rmtree(runtime, ignore_errors=True)
        if os.environ.get("NUCLEUS_E2E_KEEP"):
            print(f"kept: {work}")
        else:
            shutil.rmtree(work, ignore_errors=True)


# ── inside ───────────────────────────────────────────────────────────────────

WORK = os.environ.get("NUCLEUS_PRINT_E2E_WORK", "")


def wait(what, condition, seconds=40):
    deadline = time.time() + seconds
    while time.time() < deadline:
        value = condition()
        if value:
            return value
        time.sleep(0.2)
    raise AssertionError(f"timed out waiting for {what}")


def start(name, *command, **env):
    log = open(f"{WORK}/{name}.log", "w")
    return subprocess.Popen(command, stdout=log, stderr=subprocess.STDOUT, env={**os.environ, **env})


def start_cups():
    """A cupsd of the user's own: a copy, since AppArmor confines the system's by its path."""
    shutil.copy("/usr/sbin/cupsd", f"{WORK}/cupsd")
    for name in ("spool", "spool/tmp", "state", "cachecups", "root", "root/ssl"):
        os.makedirs(f"{WORK}/{name}")
    with open(f"{WORK}/cupsd.conf", "w") as conf:
        conf.write(f"Listen {WORK}/cups.sock\nLogLevel debug\nBrowsing Off\nPreserveJobFiles Yes\nPreserveJobHistory Yes\n"
                   "<Location />\nOrder allow,deny\nAllow all\n</Location>\n"
                   "<Policy default>\n<Limit All>\nOrder deny,allow\n</Limit>\n</Policy>\n")
    with open(f"{WORK}/cups-files.conf", "w") as conf:
        conf.write(f"User {os.getuid()}\nGroup {os.getgid()}\nSystemGroup lpadmin\nFileDevice Yes\nServerRoot {WORK}/root\n"
                   f"RequestRoot {WORK}/spool\nTempDir {WORK}/spool/tmp\nStateDir {WORK}/state\nCacheDir {WORK}/cachecups\n"
                   f"ServerBin /usr/lib/cups\nDataDir /usr/share/cups\nAccessLog {WORK}/access_log\nErrorLog {WORK}/error_log\nPageLog {WORK}/page_log\n")
    start("cupsd", f"{WORK}/cupsd", "-f", "-c", f"{WORK}/cupsd.conf", "-s", f"{WORK}/cups-files.conf")
    wait("cupsd", lambda: os.path.exists(f"{WORK}/cups.sock"))
    subprocess.run(["/usr/sbin/lpadmin", "-p", PRINTER, "-E", "-v", "file:/dev/null"], check=True)


def start_session():
    # Without Xwayland: PulseAudio's client in the shell waits for it, and it for the shell
    start("shell", "gnome-shell", "--headless", "--no-x11", "--virtual-monitor", "1600x1000", "--wayland-display=nucleus-print")
    wait("gnome-shell", lambda: os.path.exists(f"{os.environ['XDG_RUNTIME_DIR']}/nucleus-print"))
    subprocess.run(["dbus-update-activation-environment", "--all"], check=True)
    wait_for_name("org.gnome.Shell")
    start("portal-gnome", "/usr/libexec/xdg-desktop-portal-gnome", "-v")
    wait_for_name("org.freedesktop.impl.portal.desktop.gnome")
    start("portal-gtk", "/usr/libexec/xdg-desktop-portal-gtk", "-v")
    wait_for_name("org.freedesktop.impl.portal.desktop.gtk")
    start("portal", "/usr/libexec/xdg-desktop-portal", "-v")
    wait_for_name("org.freedesktop.portal.Desktop")
    # A new session shows its overview, which takes the keyboard
    time.sleep(1)
    Keyboard().press(ESCAPE)


def wait_for_name(name):
    address = os.environ["DBUS_SESSION_BUS_ADDRESS"]
    listing = ["busctl", "--user", f"--address={address}", "--no-legend", "--acquired", "list"]
    wait(name, lambda: re.search(rf"^{re.escape(name)} ", subprocess.run(listing, capture_output=True, text=True).stdout, re.M))


class Keyboard:
    """A keyboard of the compositor's own: GTK's radio buttons and text fields offer AT-SPI no action."""

    def __init__(self):
        from gi.repository import Gio, GLib
        self.glib = GLib
        self.bus = Gio.bus_get_sync(Gio.BusType.SESSION)
        self.session = self.call("/org/gnome/Mutter/RemoteDesktop", "org.gnome.Mutter.RemoteDesktop", "CreateSession")[0]
        self.notify("Start")

    def call(self, path, interface, method, parameters=None):
        return self.bus.call_sync("org.gnome.Mutter.RemoteDesktop", path, interface, method, parameters, None, 0, 5000).unpack()

    def notify(self, method, parameters=None):
        self.call(self.session, "org.gnome.Mutter.RemoteDesktop.Session", method, parameters)

    def key(self, keysym, is_down):
        self.notify("NotifyKeyboardKeysym", self.glib.Variant("(ub)", (keysym, is_down)))
        time.sleep(0.03)

    def press(self, *keysyms):
        for keysym in keysyms:
            self.key(keysym, True)
            self.key(keysym, False)
        time.sleep(0.2)

    def alt(self, letter):
        self.key(ALT, True)
        self.press(ord(letter))
        self.key(ALT, False)


class Dialog:
    """GNOME's print dialog, seen through AT-SPI."""

    def __init__(self):
        import pyatspi
        self.pyatspi = pyatspi
        self.keyboard = Keyboard()
        self.root = wait("the print dialog", self._find)
        time.sleep(1)

    def _find(self):
        for application in self.pyatspi.Registry.getDesktop(0):
            if application and "portal" in (application.name or ""):
                for window in application:
                    if window and window.getRoleName() in ("dialog", "frame", "window"):
                        return window
        return None

    def all(self, role=None, name=None):
        def matches(node):
            try:
                return (role is None or node.getRoleName() in role) and (name is None or re.fullmatch(name, node.name or ""))
            except Exception:  # A node may go while it is read
                return False
        return self.pyatspi.findAllDescendants(self.root, matches)

    def dump(self):
        for node in self.all():
            print("   ", node.getRoleName(), repr(node.name))

    def one(self, role, name):
        found = self.all(role, name)
        assert found, f"no {role} {name}"
        return found[0]

    def press(self, node):
        node.queryAction().doAction(0)
        time.sleep(0.5)

    def button(self, name):
        self.press(self.one(("push button", "button"), name))

    def go_to(self, node):
        """With the keyboard, as GTK lets no one else move the focus."""
        for _ in range(60):
            if node.getState().contains(self.pyatspi.STATE_FOCUSED):
                return
            self.keyboard.press(TAB)
        raise AssertionError(f"the keyboard does not reach {node.name}")

    def type(self, node, text):
        self.go_to(node)
        self.keyboard.press(*map(ord, text))

    def printer(self, name):
        row = self.one(("table row",), name)
        row.parent.querySelection().selectChild(row.getIndexInParent())
        time.sleep(1)  # Its options are asked from it

    def pages(self, ranges):
        self.keyboard.alt("e")  # "Pag_es:"
        assert self.one(("radio button",), "Pages:").getState().contains(self.pyatspi.STATE_CHECKED), "all pages still"
        self.type(self.one(("text", "entry"), "Pages:"), ranges)

    def reverse(self):
        self.type(self.one(("check box",), "_Reverse"), " ")


def run_demo(name, fill):
    with open(f"{REPO}/examples/print-demo/build/e2e-classpath.txt") as file:
        classpath = file.read()
    demo = start(f"demo-{name}", JAVA, "--enable-native-access=ALL-UNNAMED", "-cp", classpath, "printdemo.MainKt", "auto")
    log = f"{WORK}/demo-{name}.log"
    try:
        fill(Dialog())
        text = wait("the demo's answer", lambda: re.search(r"E2E result=(.*)", open(log).read()))
        return text.group(1)
    except BaseException:
        print(open(log).read()[-3000:])
        raise
    finally:
        demo.kill()
        demo.wait()


def pages(pdf):
    """The size of each sheet, and the page of the sample drawn on it."""
    info = subprocess.run(["pdfinfo", "-f", "1", "-l", "99", pdf], capture_output=True, text=True, check=True).stdout
    sizes = [(round(float(w)), round(float(h))) for w, h in re.findall(r"Page +\d+ size: +([\d.]+) x ([\d.]+)", info)]
    texts = subprocess.run(["pdftotext", pdf, "-"], capture_output=True, text=True, check=True).stdout.split("\f")
    return [(int(re.search(r"Page (\d)", text).group(1)), size) for text, size in zip(texts, sizes)]


def expect(actual, expected):
    assert actual == expected, f"{actual} instead of {expected}"


A4, WIDE = (595, 842), (842, 595)
SAMPLE = [(1, A4), (2, WIDE), (3, A4), (4, A4), (5, A4), (6, A4)]


def printed_file():
    """The one file the portal wrote, named after the job."""
    found = [os.path.join(folder, name) for folder, _, names in os.walk(WORK) for name in names if name == "Print Demo.pdf"]
    assert len(found) == 1, f"files: {found}"
    return found[0]


def to_file(name, expected, fill=lambda dialog: None):
    def answer(dialog):
        dialog.printer("Print to File")
        fill(dialog)
        dialog.button("Print")
    expect(run_demo(name, answer), "Printed")
    path = printed_file()
    try:
        expect(pages(path), expected)
    finally:
        os.rename(path, f"{WORK}/{name}.pdf")


def scenario_cancel():
    expect(run_demo("cancel", lambda dialog: dialog.button("Cancel")), "Canceled")


def scenario_file():
    to_file("file", SAMPLE)


def scenario_ranges():
    to_file("ranges", SAMPLE[1:3] + SAMPLE[4:5], lambda dialog: dialog.pages("2-3,5"))


def scenario_reversed():
    to_file("reversed", SAMPLE[::-1], lambda dialog: dialog.reverse())


def scenario_printer():
    def answer(dialog):
        dialog.printer(PRINTER)
        dialog.pages("4-5")
        dialog.button("Print")
    expect(run_demo("printer", answer), "Printed")
    # What the queue received, kept beside the job
    wait("the job", lambda: "Job completed" in open(f"{WORK}/error_log", errors="replace").read())
    expect(pages(f"{WORK}/spool/d00001-001"), SAMPLE[3:5])


if __name__ == "__main__":
    if "--inside" not in sys.argv:
        sys.exit(outside())
    start_cups()
    start_session()
    chosen = [name for name in sys.argv[1:] if name in SCENARIOS] or SCENARIOS
    failures = 0
    for name in chosen:
        try:
            globals()[f"scenario_{name}"]()
            print(f"PASS {name}", flush=True)
        except Exception as error:  # pylint: disable=broad-except
            failures += 1
            print(f"FAIL {name}: {error!r}", flush=True)
    sys.exit(failures)
