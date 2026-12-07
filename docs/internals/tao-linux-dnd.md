# Inbound drag-and-drop on Linux (Tao)

`window-runtime/src/main/native/src/platform/linux/dnd.rs` makes the `GtkWindow` toplevel a GTK 3 drop site (`gtk_drag_dest_set` with `DestDefaults::empty()` and `track_motion`), previews the payload during the hover, and hands enter / over / leave / drop to `TaoComposeSceneHostLinux.InboundDnDCallback`, which drives Compose through `TaoSceneDnD`. The module comment in `dnd.rs` covers coordinates and the deferred leave; this page keeps the rules a change must not break.

## Rules

- **A drag offering none of our targets is refused natively**, in `drag-motion`, without asking Compose. A browser element whose `dragstart` only sets a custom type is offered as a single `chromium/x-web-custom-data` (Chromium) or `application/x-moz-custom-clipdata` (Firefox). Compose would accept it with an empty payload, the drop could not be read, and nothing would finish it (#1027). The Kotlin callback cannot do that filtering on `hasData`: `hasData` is also false for the in-process private target (`application/x-nucleus-private`, satellite and tab drags on Wayland), which must be accepted.
- **`drag-motion` returns TRUE even when the answer is no** (`gdk_drag_status(0)`). FALSE tells GTK the widget is not a drop site: GTK forgets it for the drag (`info->widget` stays unset), so it sends no `drag-leave` and the per-drag state (`entered`, the preview, `preview_ready`) is never reset.
- **On Wayland, consecutive drags arrive on the same `GdkDragContext`.** GDK keeps one drop context per device, so the "new context → new drag" check in `drag-motion` only fires once per process. The state must be reset by the deferred leave and by every way a drop finishes, never by the context check alone.
- **Every drop is finished.** A drop handed to `onDrop` finishes with Compose's answer. Any other drop (nothing readable, or refused on the last motion) calls `gtk_drag_finish(FALSE)` right away, which destroys the offer, so the source gets `cancelled`. Left unfinished, the source gets `dnd_drop_performed` and then nothing: Chromium then refuses every further drag, even within its own page, until the Nucleus process exits.

## E2E

`scripts/linux-inbound-dnd-e2e.sh` (Linux, needs `gnome-shell`, `dbus-run-session`, `gdbus`, `python3-gi`, JDK 25): a private headless GNOME Shell per scenario, `LinuxInboundDndProbeMain` (window-runtime test sources) as the target, `scripts/linux-inbound-dnd-source.py` (GTK 3, one offered type) as the source, three drags each, carried by the shell's Clutter virtual pointer. Scenarios: `unreadable` (every session must end on the source, Compose never started), `text` (three drops), `refuse-first` (Compose refuses the first session only; the next two must be asked again and drop). `WAYLAND_DEBUG=1` on either client shows the protocol (`wl_data_offer.accept` / `set_actions` / `finish` / `destroy`).

The target needs the shell's XWayland `DISPLAY`: `TaoSyntheticDropContext` is an AWT `DropTargetContext`, and with no display AWT is headless and every drag event throws `HeadlessException` (the JNI upcall clears it and answers "no drop"). A real Wayland session has `DISPLAY`. Without it the harness shows a refusal that has nothing to do with `dnd.rs`.

## History

- #1027: unreadable drags were accepted and their drops never finished (Chromium stuck mid-drag). A Compose refusal made `drag-motion` return FALSE, so the next drag got no `drag-leave`, no fresh preview and a stale payload. The reporter's workaround (re-registering the callback reflectively ~300 ms after a refused drag) stood in for the missing leave.
