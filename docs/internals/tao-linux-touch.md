# Touch on Linux (Tao)

`window-runtime/src/main/native/src/platform/linux/touch.rs` listens to the `GtkWindow` toplevel's `event` signal for touchscreen contacts and touchpad pinches and hands them to `TaoComposeSceneHostLinux.InboundTouchCallback`. A single finger pressed in the resize band (16 px inside the edge, plus GTK's shadow ring outside it) starts a compositor resize and never reaches Compose. Trackpad gestures are covered in [tao-trackpad.md](tao-trackpad.md).

## Rule: translate from the event's own GdkWindow

An undecorated Wayland window carries GTK's client-side shadow. GTK covers the 10 px grip ring around the content with input-only border GdkWindows, one per edge and corner, and an event there has coordinates **local to that strip**. `to_physical_fixed` therefore walks from `event.window()` up to the toplevel before doing anything else. Without it, a finger 4 px outside the right edge reads as `x = 4` in the toplevel, which is in the shadow left of the content, and dragging it resizes the left edge (same for bottom / top). Strip-local coordinates always read as left of and above the content, so the left and top strips worked by accident. The mouse path does the same walk in tao (`event_coords_to_toplevel`).

## E2E

- `scripts/linux-touch-resize-e2e.py [--scale 2]` (needs `gnome-shell`, `dbus-run-session`, `gdbus`, JDK 25): private headless GNOME Shells with a Clutter virtual touchscreen, `LinuxTouchResizeProbeMain` (window-runtime test sources) as the target. Every edge and corner, outside and inside, must resize itself; touches in the content must reach Compose where the finger is.
- `LinuxTrackpadPinchHeadfulCases` injects a pinch on a child GdkWindow, so the translation is also covered in CI, where Xvfb gives the window no shadow ring.
