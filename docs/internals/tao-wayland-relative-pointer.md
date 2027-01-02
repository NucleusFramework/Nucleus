# Relative pointer motion on Wayland

A moving popup changes its local pointer coordinates even if the pointer
stays still. For a drag that moves its own surface, open a subscription
once on the Tao event-loop thread and subtract successive samples.

```kotlin
val pointer = window.openRelativePointer() ?: return
var previous = pointer.position()
// In each motion handler on the same thread:
val current = pointer.position()
val dx = current[0] - previous[0]
val dy = current[1] - previous[1]
previous = current
// On release or cancellation:
pointer.close()
```

The samples are cumulative accelerated deltas, in logical pixels, from the
default seat. They are independent of surface placement. The subscription
does not grab the pointer, move it, or change focus. Motion follows the
seat, so the caller should use it only during its own gesture. Destroying
the window closes the stream. A missing seat, pointer or compositor protocol,
an unrealized window, X11 and other platforms all yield null.

Opening a stream performs a Wayland registry round trip on a private queue.
The new relative pointer inherits the GTK queue, so GTK dispatches motion
and owns the borrowed pointer throughout. Do not open a stream per event.
The native regression test in
`window-runtime/src/test/native/linux/nucleus_tao_relative_pointer_test.c`
covers missing protocol, failed listener registration, fractional motion
and cleanup with a simulated compositor.
