# Touchscreen input on Linux (Tao)

`window-runtime/src/main/native/src/platform/linux/touch.rs` turns `GdkEventTouch` into Compose `PointerType.Touch` pointers. Its module comment covers coordinates and finger ids; this page keeps the rules a change must not break.

## Rules

- **A touchscreen contact must never also reach Compose as a mouse event.** The mouse path uses the single-pointer `sendPointerEvent`, which does not carry the finger, so Compose releases it at once (0 ms, 0 px: a tap) and presses it again on the next touch move. Tap-then-drag gestures then fire on an ordinary pan.
- **GDK reports the first contact through the pointer events too**, on the master pointer, with the touchscreen as the *source* device: tao's handlers skip them with `is_touchscreen(event.source_device())`.
  - X11 and Wayland: an `EnterNotify` (`GDK_CROSSING_TOUCH_BEGIN`) and a `LeaveNotify` (`GDK_CROSSING_TOUCH_END`), made by GDK.
  - X11 only: a `MotionNotify` at the contact point just before `TouchBegin`, sent by the X server when the contact is not where its pointer was (#1110). `gdk_event_get_pointer_emulated` is **false** on it: only the source device tells.
- **A finger press ends the compositor grab** (`endCompositorGrab()`), like a mouse press does: a touch-only session has no mouse motion to do it after a finger resized the window.

## E2E

`scripts/linux-touch-e2e.sh [x11|wayland]` (needs `gnome-shell`, `dbus-run-session`, `gdbus`, JDK 25): a private headless GNOME Shell per backend, `LinuxTouchProbeMain` (window-runtime test sources), fingers and mouse from the shell's Clutter virtual devices. `TOUCH_E2E_CLASSPATH_PREFIX=<dir>` loads another build of `libnucleus_tao.so`, to check that the scenarios fail without a fix.

- The virtual pointer is born at 0,0, on GNOME's hot corner: it opens the overview, which then takes every touch. The script creates the devices first, parks the pointer, then closes the overview.
- A second drag from the same point does not show #1110: the X pointer is already there, so no motion reaches Compose as a new position. The `after-mouse` scenario moves the mouse away first.

## History

- #1110: the issue blamed the mouse `Enter` Compose reports on an emulated X11 `EnterNotify`. That one was already skipped; the `Enter` was Compose's own reading of the emulated `MotionNotify`.
