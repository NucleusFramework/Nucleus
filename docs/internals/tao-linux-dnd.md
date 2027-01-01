# Inbound drag-and-drop on Linux (Tao)

`window-runtime/src/main/native/src/platform/linux/dnd.rs` makes the `GtkWindow` toplevel a GTK 3 drop site (`gtk_drag_dest_set` with `DestDefaults::empty()` and `track_motion`), previews the payload during the hover, and hands enter / over / leave / drop to `TaoComposeSceneHostLinux.InboundDnDCallback`, which drives Compose through `TaoSceneDnD`. The module comment in `dnd.rs` covers coordinates and the deferred leave; this page keeps the rules a change must not break.

## Rules

- **A drag offering none of our targets is refused natively**, in `drag-motion`, without asking Compose. A browser element whose `dragstart` only sets a custom type is offered as a single `chromium/x-web-custom-data` (Chromium) or `application/x-moz-custom-clipdata` (Firefox). Compose would accept it with an empty payload, the drop could not be read, and nothing would finish it (#1027). The Kotlin callback cannot do that filtering on `hasData`: `hasData` is also false for the in-process private target (`application/x-nucleus-private`, satellite and tab drags on Wayland), which must be accepted.
- **`drag-motion` returns TRUE even when the answer is no** (`gdk_drag_status(0)`). FALSE tells GTK the widget is not a drop site: GTK forgets it for the drag (`info->widget` stays unset), so it sends no `drag-leave` and the per-drag state (`entered`, the preview, `preview_ready`) is never reset.
- **On Wayland, consecutive drags arrive on the same `GdkDragContext`.** GDK keeps one drop context per device, so the "new context → new drag" check in `drag-motion` only fires once per process. The state must be reset by the deferred leave and by every way a drop finishes, never by the context check alone.
- **Every drop is finished.** A drop handed to `onDrop` finishes with Compose's answer. Any other drop (nothing readable, or refused on the last motion) calls `gtk_drag_finish(FALSE)` right away, which destroys the offer, so the source gets `cancelled`. Left unfinished, the source gets `dnd_drop_performed` and then nothing: Chromium then refuses every further drag, even within its own page, until the Nucleus process exits.

## E2E

`scripts/linux-inbound-dnd-e2e.sh` (Linux, needs `gnome-shell`, `dbus-run-session`, `gdbus`, `python3-gi`, JDK 25): a private headless GNOME Shell per scenario, `LinuxInboundDndProbeMain` (window-runtime test sources) as the target, `scripts/linux-inbound-dnd-source.py` (GTK 3, one offered type) as the source, three drags each, carried by the shell's Clutter virtual pointer. Scenarios: `unreadable` (every session must end on the source, Compose never started), `text` (three drops), `refuse-first` (Compose refuses the first session only; the next two must be asked again and drop). `WAYLAND_DEBUG=1` on either client shows the protocol (`wl_data_offer.accept` / `set_actions` / `finish` / `destroy`).

The target is given the shell's XWayland `DISPLAY` so that it runs like an app in a real Wayland session, with AWT drop events (see below).

## The event Compose receives

`TaoSceneDnD` hands Compose a `DragAndDropEvent` whose `nativeEvent` is built by `TaoInboundDragEvents` (all three desktop hosts, not only Linux):

- **A synthetic AWT `DropTargetDragEvent` / `DropTargetDropEvent`** wherever AWT can build one. Compose's `event.awtTransferable` only recognises those two classes (#912). They need a `DropTargetContext`, which only a `java.awt.dnd.DropTarget` can create (`TaoSyntheticDropContext`).
- **A `TaoPlainDragEvent`** where it cannot: AWT is headless (`-Djava.awt.headless=true`, or Linux with no `DISPLAY`, where the JDK decides so by itself: a Wayland session without XWayland), since every `DropTarget` constructor then throws `HeadlessException`, which used to refuse every drag (the JNI upcall cleared the exception and answered "no drop"). Here `event.awtTransferable` throws and the application reads `event.taoPayload`. The same event is built when the runtime has no `java.desktop` module, where `java.awt.Component` does not load.

Without `java.desktop`, stock Compose (1.13) does not start: it references `java.awt.HeadlessException` when `RootNodeOwner` sets a scene up. An app built with `nucleusOptimization { noJavaDesktop = true }` does, and its patched `event.awtTransferable` reads the same event through `NoJavaDesktopHooks.dropTransferable` ([no-java-desktop.md](no-java-desktop.md)).

Rules:

- The choice is made once per process, from `NoJavaDesktopHooks.isAbsent` and `GraphicsEnvironment.isHeadless()`, never by catching the failure. Each AWT branch also tests `isAbsent` itself: it is a constant in a `noJavaDesktop` native image, which then drops the branch.
- Every class of `java.desktop` on the drag path stays in `TaoSyntheticAwtDnd.kt`, behind `TaoAwtDragEvents`. Code reading an inbound event (`taoPayload`, `positionInWindowPx`) tests for the `TaoInboundDragEvent` interface: an `is` against an AWT class, or against a class extending one, throws `NoClassDefFoundError` without `java.desktop`.
- The data types of the outbound path (`Transferable`, `DataFlavor`, Compose's `DragAndDropTransferable`) are in `java.datatransfer` and need nothing else.

`TaoHeadlessDndTest` runs both cases in JVMs of their own: `-Djava.awt.headless=true` with a real scene, `--limit-modules java.base,java.datatransfer` for the events and the transferables only (no scene, for the reason above).

## History

- #1027: unreadable drags were accepted and their drops never finished (Chromium stuck mid-drag). A Compose refusal made `drag-motion` return FALSE, so the next drag got no `drag-leave`, no fresh preview and a stale payload. The reporter's workaround (re-registering the callback reflectively ~300 ms after a refused drag) stood in for the missing leave.
