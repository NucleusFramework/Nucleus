#!/usr/bin/env python3
"""A misbehaving Secret Service for the secure-storage E2E tests.

Everything is locked; unlocking returns a prompt. What the prompt does depends on FAKE_PROMPT:
- "hang" (default): Prompt() is accepted but Completed is never emitted, the situation of
  gnome-keyring when several processes ask to unlock at once (mitya57/secretstorage#33), which
  leaves a client waiting forever;
- "dismiss": Completed(dismissed=true), as when the user cancels the unlock dialog.

FAKE_OPEN_SESSION_FAILURES=<n> makes the first n OpenSession calls fail, as kwalletd does for a
Diffie-Hellman public key shorter than 128 bytes (mitya57/secretstorage#48).

Usage: DBUS_SESSION_BUS_ADDRESS=<private bus> python3 hanging_secret_service.py
Prints READY once it owns org.freedesktop.secrets.
"""
import os
import secrets
import sys

import gi

gi.require_version("Gio", "2.0")
from gi.repository import Gio, GLib  # noqa: E402

# RFC 2409 second Oakley group, the one the Secret Service DH algorithm uses.
PRIME = int(
    "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A0879"
    "8E3404DDEF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B"
    "0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE649286651ECE65381FFFFFFFFFFFFFFFF",
    16,
)
ROOT = "/org/freedesktop/secrets"
COLLECTION = ROOT + "/collection/login"
ITEM = COLLECTION + "/1"
PROMPT = ROOT + "/prompt/p1"

XML = """
<node>
  <interface name="org.freedesktop.Secret.Service">
    <method name="OpenSession">
      <arg direction="in" type="s" name="algorithm"/>
      <arg direction="in" type="v" name="input"/>
      <arg direction="out" type="v" name="output"/>
      <arg direction="out" type="o" name="result"/>
    </method>
    <method name="SearchItems">
      <arg direction="in" type="a{ss}" name="attributes"/>
      <arg direction="out" type="ao" name="unlocked"/>
      <arg direction="out" type="ao" name="locked"/>
    </method>
    <method name="Unlock">
      <arg direction="in" type="ao" name="objects"/>
      <arg direction="out" type="ao" name="unlocked"/>
      <arg direction="out" type="o" name="prompt"/>
    </method>
    <method name="ReadAlias">
      <arg direction="in" type="s" name="name"/>
      <arg direction="out" type="o" name="collection"/>
    </method>
    <property name="Collections" type="ao" access="read"/>
  </interface>
  <interface name="org.freedesktop.Secret.Collection">
    <method name="SearchItems">
      <arg direction="in" type="a{ss}" name="attributes"/>
      <arg direction="out" type="ao" name="results"/>
    </method>
    <property name="Locked" type="b" access="read"/>
    <property name="Label" type="s" access="readwrite"/>
    <property name="Items" type="ao" access="read"/>
  </interface>
  <interface name="org.freedesktop.Secret.Item">
    <property name="Locked" type="b" access="read"/>
    <property name="Label" type="s" access="readwrite"/>
    <property name="Attributes" type="a{ss}" access="readwrite"/>
  </interface>
  <interface name="org.freedesktop.Secret.Prompt">
    <method name="Prompt">
      <arg direction="in" type="s" name="window-id"/>
    </method>
    <method name="Dismiss"/>
    <signal name="Completed">
      <arg type="b" name="dismissed"/>
      <arg type="v" name="result"/>
    </signal>
  </interface>
</node>
"""


PROMPT_MODE = os.environ.get("FAKE_PROMPT", "hang")
open_session_failures = int(os.environ.get("FAKE_OPEN_SESSION_FAILURES", "0"))


def log(*parts):
    print("[hanging-secret-service]", *parts, file=sys.stderr, flush=True)


def on_call(connection, sender, path, interface, method, params, invocation):
    global open_session_failures
    log(path, interface, method)
    if method == "OpenSession" and open_session_failures > 0:
        open_session_failures -= 1
        invocation.return_dbus_error("org.freedesktop.DBus.Error.InvalidArgs", "Client public key size is invalid")
    elif method == "OpenSession":
        algorithm = params.unpack()[0]
        if algorithm == "plain":
            output = GLib.Variant("s", "")
        else:
            private = int.from_bytes(secrets.token_bytes(128), "big") % (PRIME - 2) + 1
            public = pow(2, private, PRIME).to_bytes(128, "big")
            output = GLib.Variant("ay", public)
        invocation.return_value(GLib.Variant("(vo)", (output, ROOT + "/session/s1")))
    elif method == "SearchItems" and interface == "org.freedesktop.Secret.Service":
        invocation.return_value(GLib.Variant("(aoao)", ([], [ITEM])))
    elif method == "SearchItems":
        invocation.return_value(GLib.Variant("(ao)", ([ITEM],)))
    elif method == "Unlock":
        invocation.return_value(GLib.Variant("(aoo)", ([], PROMPT)))
    elif method == "ReadAlias":
        invocation.return_value(GLib.Variant("(o)", (COLLECTION,)))
    elif method == "Prompt":
        invocation.return_value(None)
        if PROMPT_MODE == "dismiss":
            # As the user cancelling the dialog; "hang" never completes.
            def complete():
                connection.emit_signal(
                    None, PROMPT, "org.freedesktop.Secret.Prompt", "Completed",
                    GLib.Variant("(bv)", (True, GLib.Variant("s", ""))),
                )
                return False

            GLib.idle_add(complete)
    elif method == "Dismiss":
        invocation.return_value(None)
    else:
        invocation.return_dbus_error("org.freedesktop.DBus.Error.UnknownMethod", method)


def on_get(connection, sender, path, interface, name):
    log("get", path, interface, name)
    if name == "Locked":
        return GLib.Variant("b", True)
    if name == "Collections" or name == "Items":
        return GLib.Variant("ao", [COLLECTION] if name == "Collections" else [ITEM])
    if name == "Label":
        return GLib.Variant("s", "login")
    if name == "Attributes":
        return GLib.Variant("a{ss}", {})
    return None


def main():
    address = os.environ["DBUS_SESSION_BUS_ADDRESS"]
    connection = Gio.DBusConnection.new_for_address_sync(
        address,
        Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION,
        None,
        None,
    )
    node = Gio.DBusNodeInfo.new_for_xml(XML)
    paths = {
        ROOT: "org.freedesktop.Secret.Service",
        COLLECTION: "org.freedesktop.Secret.Collection",
        ITEM: "org.freedesktop.Secret.Item",
        PROMPT: "org.freedesktop.Secret.Prompt",
    }
    for path, interface in paths.items():
        connection.register_object(path, node.lookup_interface(interface), on_call, on_get, None)
    # Session objects are only closed by clients; accept anything under the session path.
    loop = GLib.MainLoop()

    def acquired(*_):
        print("READY", flush=True)

    Gio.bus_own_name_on_connection(
        connection, "org.freedesktop.secrets", Gio.BusNameOwnerFlags.NONE, acquired, lambda *_: loop.quit()
    )
    loop.run()


if __name__ == "__main__":
    main()
