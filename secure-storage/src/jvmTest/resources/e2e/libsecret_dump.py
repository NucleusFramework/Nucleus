#!/usr/bin/env python3
"""Lists what the Secret Service holds for one service, through libsecret: an oracle that shares
no code with secure-storage (keyring-rs / zbus on our side, GLib / libsecret here).

Usage: DBUS_SESSION_BUS_ADDRESS=<bus> python3 libsecret_dump.py <base64 service>
Prints one line per item whose `service` attribute matches, in every collection:
  ITEM <base64 username> <base64 secret>
then `END <count>`.
"""
import base64
import sys

import gi

gi.require_version("Secret", "1")
from gi.repository import Secret  # noqa: E402


def main():
    service_name = base64.b64decode(sys.argv[1]).decode("utf-8")
    service = Secret.Service.get_sync(Secret.ServiceFlags.OPEN_SESSION | Secret.ServiceFlags.LOAD_COLLECTIONS, None)
    flags = Secret.SearchFlags.ALL | Secret.SearchFlags.UNLOCK | Secret.SearchFlags.LOAD_SECRETS
    items = service.search_sync(None, {"service": service_name}, flags, None)
    for item in items:
        attributes = item.get_attributes()
        secret = item.get_secret()
        value = bytes(secret.get()) if secret is not None else b""
        username = attributes.get("username", "")
        print("ITEM", base64.b64encode(username.encode("utf-8")).decode(), base64.b64encode(value).decode())
    print("END", len(items))


if __name__ == "__main__":
    main()
