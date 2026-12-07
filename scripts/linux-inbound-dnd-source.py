#!/usr/bin/env python3
# Drag source for scripts/linux-inbound-dnd-e2e.sh (#1027): a GTK 3 window
# whose drag offers exactly ONE type, given as argv[1] (a browser element's
# custom type alone is offered as `chromium/x-web-custom-data` by Chromium,
# `application/x-moz-custom-clipdata` by Firefox). Prints every source-side
# signal on stdout so the driver can tell whether each session ended.
import sys

import gi

gi.require_version("Gdk", "3.0")
gi.require_version("Gtk", "3.0")
from gi.repository import Gdk, Gtk  # noqa: E402

mime = sys.argv[1] if len(sys.argv) > 1 else "application/x-example"


def log(*parts):
    print("[src]", *parts, flush=True)


def on_data_get(_widget, _ctx, data, _info, _time):
    log("drag-data-get")
    data.set(Gdk.Atom.intern(mime, False), 8, b"x")


def on_failed(_widget, _ctx, result):
    log("drag-failed result=%s" % result.value_nick)
    return True


win = Gtk.Window(title="nucleus-dnd-source")
win.set_default_size(300, 300)
box = Gtk.EventBox()
box.add(Gtk.Label(label="drag me"))
win.add(box)
box.drag_source_set(
    Gdk.ModifierType.BUTTON1_MASK,
    [Gtk.TargetEntry.new(mime, 0, 1)],
    Gdk.DragAction.COPY | Gdk.DragAction.MOVE,
)
box.connect("button-press-event", lambda _w, e: (log("press"), False)[1])
box.connect("drag-begin", lambda _w, _c: log("drag-begin"))
box.connect("drag-data-get", on_data_get)
box.connect("drag-failed", on_failed)
box.connect("drag-end", lambda _w, c: log("drag-end action=%d" % int(c.get_selected_action())))
win.connect("destroy", Gtk.main_quit)
win.show_all()
log("up")
Gtk.main()
