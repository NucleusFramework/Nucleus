#!/usr/bin/python3
"""Fake logind / UPower / power-profiles-daemon / portals for the power-monitor E2E and torture tests.

Usage: fake_power_services.py SERVICE[,SERVICE...] [OPTION...]
  services: login1, upower, ppd, ppd-old, portal-profile, portal-inhibit
  options:  nosession   GetSession("auto") fails and user/self has no display session
            usersession GetSession("auto") fails, user/self's Display names the session
            deny-inhibit  Inhibit() fails with AccessDenied
            portal-deny   the portal's CreateMonitor answers Response 2 (cancelled)
            response-delay=MS  the portal answers CreateMonitor MS later
            create-delay=MS    the portal blocks MS before replying to CreateMonitor (a starved
                               portal: past the client's 2 s call timeout)

Serves on DBUS_SESSION_BUS_ADDRESS (the tests point the system bus at the same private daemon).
Prints "ready" once every name is owned, then reads one command per line on stdin and answers
"ok" (or a "VALUE ..." line, then "ok"). Asynchronous notices are printed as "NOTE ..." lines.

    sleep 1|0 / shutdown 1|0          PrepareForSleep / PrepareForShutdown
    battery 1|0 / warning N / present 1|0
    profile NAME / saver 1|0 / locked 1|0
    portal-state SCREENSAVER SESSION_STATE   Inhibit monitor StateChanged
    delay USEC                         InhibitDelayMaxUSec
    inhibitors                         VALUE sleep=N shutdown=M (inhibitors still held)
    portal-open                        VALUE requests=N sessions=M (portal objects still open)
    released WHAT TIMEOUT_MS           VALUE <ms from the last PrepareFor* to the release> | VALUE timeout
    drop NAME / own NAME               lose / take a bus name back (NameOwnerChanged)
    burst N                            N identical PropertiesChanged of UPower
"""
import os
import select
import sys
import time
import warnings

from gi.repository import Gio, GLib

warnings.filterwarnings("ignore", category=DeprecationWarning)

SERVICES = set(sys.argv[1].split(","))
OPTIONS = set(sys.argv[2:])
OPTION_VALUES = dict(o.split("=", 1) for o in OPTIONS if "=" in o)

LOGIN_XML = """
<node>
 <interface name="org.freedesktop.login1.Manager">
  <method name="Inhibit"><arg type="s"/><arg type="s"/><arg type="s"/><arg type="s"/><arg type="h" direction="out"/></method>
  <method name="GetSession"><arg type="s"/><arg type="o" direction="out"/></method>
  <property name="InhibitDelayMaxUSec" type="t" access="read"/>
  <signal name="PrepareForSleep"><arg type="b"/></signal>
  <signal name="PrepareForShutdown"><arg type="b"/></signal>
 </interface>
 <interface name="org.freedesktop.login1.Session"><property name="LockedHint" type="b" access="read"/></interface>
 <interface name="org.freedesktop.login1.User"><property name="Display" type="(so)" access="read"/></interface>
</node>"""
UPOWER_XML = """
<node>
 <interface name="org.freedesktop.UPower"><property name="OnBattery" type="b" access="read"/></interface>
 <interface name="org.freedesktop.UPower.Device">
  <property name="WarningLevel" type="u" access="read"/><property name="IsPresent" type="b" access="read"/>
 </interface>
</node>"""
PPD_XML = """
<node>
 <interface name="org.freedesktop.UPower.PowerProfiles"><property name="ActiveProfile" type="s" access="read"/></interface>
 <interface name="net.hadess.PowerProfiles"><property name="ActiveProfile" type="s" access="read"/></interface>
</node>"""
PORTAL_XML = """
<node>
 <interface name="org.freedesktop.portal.PowerProfileMonitor">
  <property name="power-saver-enabled" type="b" access="read"/>
 </interface>
 <interface name="org.freedesktop.portal.Inhibit">
  <method name="CreateMonitor"><arg type="s"/><arg type="a{sv}"/><arg type="o" direction="out"/></method>
  <method name="QueryEndResponse"><arg type="o"/></method>
  <signal name="StateChanged"><arg type="o"/><arg type="a{sv}"/></signal>
 </interface>
 <interface name="org.freedesktop.portal.Request">
  <method name="Close"/>
  <signal name="Response"><arg type="u"/><arg type="a{sv}"/></signal>
 </interface>
 <interface name="org.freedesktop.portal.Session"><method name="Close"/></interface>
</node>"""

SESSION_PATH = "/org/freedesktop/login1/session/_31"
state = {
    "delay": 5_000_000, "locked": False, "battery": False, "warning": 1, "present": True,
    "profile": "balanced", "saver": False,
}
inhibitors = []          # [what, read end of the pipe, released at (monotonic) or None]
last_prepare = {}        # what -> monotonic time of the last PrepareFor*(true)
portal_sessions = {}     # session path -> registration id
pending_requests = {}    # request path -> (registration id, session path)
conn = None
owned = {}               # name -> owner id
pending_names = set()


def iface(xml, name):
    return Gio.DBusNodeInfo.new_for_xml(xml).lookup_interface(name)


def note(text):
    print("NOTE " + text, flush=True)


def emit(path, interface, member, params):
    conn.emit_signal(None, path, interface, member, params)
    conn.flush_sync(None)


def props_changed(path, interface, changed):
    emit(path, "org.freedesktop.DBus.Properties", "PropertiesChanged",
         GLib.Variant("(sa{sv}as)", (interface, changed, [])))


def poll_released():
    now = time.monotonic()
    for entry in inhibitors:
        if entry[2] is None:
            ready, _, _ = select.select([entry[1]], [], [], 0)
            if ready:
                entry[2] = now


# --- logind -----------------------------------------------------------------------------------

def login_call(connection, sender, path, interface, method, params, invocation):
    if method == "Inhibit":
        what, who, why, mode = params.unpack()
        if "deny-inhibit" in OPTIONS:
            invocation.return_dbus_error("org.freedesktop.DBus.Error.AccessDenied", "denied by the test")
            return
        read_end, write_end = os.pipe()
        fds = Gio.UnixFDList.new()
        index = fds.append(write_end)
        os.close(write_end)
        inhibitors.append([what, read_end, None])
        note(f"inhibit {what} {mode} who={who}")
        invocation.return_value_with_unix_fd_list(GLib.Variant("(h)", (index,)), fds)
    elif method == "GetSession":
        if "nosession" in OPTIONS or "usersession" in OPTIONS:
            invocation.return_dbus_error("org.freedesktop.login1.NoSessionForPID", "no session")
        else:
            invocation.return_value(GLib.Variant("(o)", (SESSION_PATH,)))


def login_get(connection, sender, path, interface, name):
    if name == "InhibitDelayMaxUSec":
        return GLib.Variant("t", state["delay"])
    if name == "LockedHint":
        return GLib.Variant("b", state["locked"])
    if name == "Display":
        if "usersession" in OPTIONS:
            return GLib.Variant("(so)", ("31", SESSION_PATH))
        return GLib.Variant("(so)", ("", "/"))
    return None


# --- UPower / profiles ------------------------------------------------------------------------

def upower_get(connection, sender, path, interface, name):
    return {
        "OnBattery": GLib.Variant("b", state["battery"]),
        "WarningLevel": GLib.Variant("u", state["warning"]),
        "IsPresent": GLib.Variant("b", state["present"]),
    }[name]


def ppd_get(connection, sender, path, interface, name):
    return GLib.Variant("s", state["profile"])


# --- portal -----------------------------------------------------------------------------------

def portal_get(connection, sender, path, interface, name):
    return GLib.Variant("b", state["saver"])


def portal_call(connection, sender, path, interface, method, params, invocation):
    if method == "CreateMonitor":
        window, options = params.unpack()
        token = sender.lstrip(":").replace(".", "_")
        request = f"/org/freedesktop/portal/desktop/request/{token}/{options['handle_token']}"
        session = f"/org/freedesktop/portal/desktop/session/{token}/{options['session_handle_token']}"
        request_id = conn.register_object(request, iface(PORTAL_XML, "org.freedesktop.portal.Request"),
                                          request_call, None, None)
        pending_requests[request] = (request_id, session)
        time.sleep(int(OPTION_VALUES.get("create-delay", "0")) / 1000)
        invocation.return_value(GLib.Variant("(o)", (request,)))
        code = 2 if "portal-deny" in OPTIONS else 0

        def respond():
            if request not in pending_requests:
                return False  # closed before the answer
            conn.unregister_object(pending_requests.pop(request)[0])
            if code == 0:
                portal_sessions[session] = conn.register_object(
                    session, iface(PORTAL_XML, "org.freedesktop.portal.Session"), session_call, None, None)
            emit(request, "org.freedesktop.portal.Request", "Response", GLib.Variant("(ua{sv})", (code, {})))
            note(f"monitor {session}" if code == 0 else f"monitor-denied {session}")
            return False

        GLib.timeout_add(int(OPTION_VALUES.get("response-delay", "0")), respond)
    elif method == "QueryEndResponse":
        note(f"query-end-response {params.unpack()[0]}")
        invocation.return_value(None)


def request_call(connection, sender, path, interface, method, params, invocation):
    note(f"request-closed {path}")
    conn.unregister_object(pending_requests.pop(path)[0])
    invocation.return_value(None)


def session_call(connection, sender, path, interface, method, params, invocation):
    note(f"session-closed {path}")
    conn.unregister_object(portal_sessions.pop(path))
    invocation.return_value(None)


def portal_state(screensaver, session_state):
    for session in list(portal_sessions):
        emit("/org/freedesktop/portal/desktop", "org.freedesktop.portal.Inhibit", "StateChanged",
             GLib.Variant("(oa{sv})", (session, {
                 "screensaver-active": GLib.Variant("b", screensaver),
                 "session-state": GLib.Variant("u", session_state),
             })))


# --- commands ---------------------------------------------------------------------------------

def command(parts):
    name = parts[0]
    if name == "sleep":
        start = parts[1] == "1"
        if start:
            last_prepare["sleep"] = time.monotonic()
        emit("/org/freedesktop/login1", "org.freedesktop.login1.Manager", "PrepareForSleep",
             GLib.Variant("(b)", (start,)))
    elif name == "shutdown":
        start = parts[1] == "1"
        if start:
            last_prepare["shutdown"] = time.monotonic()
        emit("/org/freedesktop/login1", "org.freedesktop.login1.Manager", "PrepareForShutdown",
             GLib.Variant("(b)", (start,)))
    elif name == "battery":
        state["battery"] = parts[1] == "1"
        props_changed("/org/freedesktop/UPower", "org.freedesktop.UPower",
                      {"OnBattery": GLib.Variant("b", state["battery"])})
    elif name == "warning":
        state["warning"] = int(parts[1])
        props_changed("/org/freedesktop/UPower/devices/DisplayDevice", "org.freedesktop.UPower.Device",
                      {"WarningLevel": GLib.Variant("u", state["warning"])})
    elif name == "present":
        state["present"] = parts[1] == "1"
        props_changed("/org/freedesktop/UPower/devices/DisplayDevice", "org.freedesktop.UPower.Device",
                      {"IsPresent": GLib.Variant("b", state["present"])})
    elif name == "profile":
        state["profile"] = parts[1]
        for svc, path, interface in (("ppd", "/org/freedesktop/UPower/PowerProfiles",
                                      "org.freedesktop.UPower.PowerProfiles"),
                                     ("ppd-old", "/net/hadess/PowerProfiles", "net.hadess.PowerProfiles")):
            if svc in SERVICES:
                props_changed(path, interface, {"ActiveProfile": GLib.Variant("s", parts[1])})
    elif name == "saver":
        state["saver"] = parts[1] == "1"
        props_changed("/org/freedesktop/portal/desktop", "org.freedesktop.portal.PowerProfileMonitor",
                      {"power-saver-enabled": GLib.Variant("b", state["saver"])})
    elif name == "locked":
        state["locked"] = parts[1] == "1"
        props_changed(SESSION_PATH, "org.freedesktop.login1.Session",
                      {"LockedHint": GLib.Variant("b", state["locked"])})
    elif name == "portal-state":
        portal_state(parts[1] == "1", int(parts[2]))
    elif name == "delay":
        state["delay"] = int(parts[1])
    elif name == "inhibitors":
        poll_released()
        held = {"sleep": 0, "shutdown": 0}
        for what, _, released in inhibitors:
            if released is None:
                held[what] = held.get(what, 0) + 1
        print(f"VALUE sleep={held['sleep']} shutdown={held['shutdown']}", flush=True)
    elif name == "released":
        what, timeout = parts[1], int(parts[2]) / 1000
        deadline = time.monotonic() + timeout
        answer = "timeout"
        while time.monotonic() < deadline:
            poll_released()
            started = last_prepare.get(what, 0)
            done = [e[2] for e in inhibitors if e[0] == what and e[2] is not None and e[2] >= started]
            live = [e for e in inhibitors if e[0] == what and e[2] is None]
            if done and not live:
                answer = str(int((max(done) - started) * 1000))
                break
            time.sleep(0.005)
        print(f"VALUE {answer}", flush=True)
    elif name == "portal-open":
        print(f"VALUE requests={len(pending_requests)} sessions={len(portal_sessions)}", flush=True)
    elif name == "drop":
        Gio.bus_unown_name(owned.pop(parts[1]))
        conn.flush_sync(None)
    elif name == "own":
        own(parts[1], announce=False)
    elif name == "burst":
        for _ in range(int(parts[1])):
            props_changed("/org/freedesktop/UPower", "org.freedesktop.UPower",
                          {"OnBattery": GLib.Variant("b", state["battery"])})


def on_stdin(channel, condition):
    line = channel.readline()
    if not line:
        loop.quit()
        return False
    parts = line.split()
    if parts:
        command(parts)
    print("ok", flush=True)
    return True


NAMES = {
    "login1": "org.freedesktop.login1",
    "upower": "org.freedesktop.UPower",
    "ppd": "org.freedesktop.UPower.PowerProfiles",
    "ppd-old": "net.hadess.PowerProfiles",
    "portal-profile": "org.freedesktop.portal.Desktop",
    "portal-inhibit": "org.freedesktop.portal.Desktop",
}


def own(name, announce=True):
    def acquired(connection, owned_name):
        pending_names.discard(owned_name)
        if announce and not pending_names:
            print("ready", flush=True)

    if announce:
        pending_names.add(name)
    owned[name] = Gio.bus_own_name_on_connection(conn, name, Gio.BusNameOwnerFlags.NONE, acquired, None)


def main():
    global conn
    conn = Gio.bus_get_sync(Gio.BusType.SESSION, None)
    if "login1" in SERVICES:
        conn.register_object("/org/freedesktop/login1", iface(LOGIN_XML, "org.freedesktop.login1.Manager"),
                             login_call, login_get, None)
        conn.register_object(SESSION_PATH, iface(LOGIN_XML, "org.freedesktop.login1.Session"),
                             None, login_get, None)
        conn.register_object("/org/freedesktop/login1/user/self", iface(LOGIN_XML, "org.freedesktop.login1.User"),
                             None, login_get, None)
    if "upower" in SERVICES:
        conn.register_object("/org/freedesktop/UPower", iface(UPOWER_XML, "org.freedesktop.UPower"),
                             None, upower_get, None)
        conn.register_object("/org/freedesktop/UPower/devices/DisplayDevice",
                             iface(UPOWER_XML, "org.freedesktop.UPower.Device"), None, upower_get, None)
    if "ppd" in SERVICES:
        conn.register_object("/org/freedesktop/UPower/PowerProfiles",
                             iface(PPD_XML, "org.freedesktop.UPower.PowerProfiles"), None, ppd_get, None)
    if "ppd-old" in SERVICES:
        conn.register_object("/net/hadess/PowerProfiles", iface(PPD_XML, "net.hadess.PowerProfiles"),
                             None, ppd_get, None)
    if "portal-profile" in SERVICES:
        conn.register_object("/org/freedesktop/portal/desktop",
                             iface(PORTAL_XML, "org.freedesktop.portal.PowerProfileMonitor"), None, portal_get, None)
    if "portal-inhibit" in SERVICES:
        conn.register_object("/org/freedesktop/portal/desktop", iface(PORTAL_XML, "org.freedesktop.portal.Inhibit"),
                             portal_call, None, None)
    for name in sorted({NAMES[s] for s in SERVICES}):
        own(name)
    GLib.io_add_watch(GLib.IOChannel.unix_new(sys.stdin.fileno()), GLib.IO_IN | GLib.IO_HUP, on_stdin)


loop = GLib.MainLoop()
main()
loop.run()
