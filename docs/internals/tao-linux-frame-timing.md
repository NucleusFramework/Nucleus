# Tao Linux/Wayland frame timing (#444)

`window-runtime` - **The only window runtime** — no-AWT window shell over the Rust `tao` crate via JNI (Metal on macOS, EGL on Linux, ANGLE/GLES on Windows), single native event-loop thread as `Dispatchers.Main`. **Linux/Wayland frame timing (#444)**: Tao's GTK `draw` and `configure-event` handlers only post to its event channel, so `RedrawRequested` / `Resized` reach the host *after* GDK has already committed the toplevel; during a resize burst `TaoComposeSceneHostLinux` therefore renders from a real `draw` hook (`nativeConnectToplevelDraw`, size read with `gtk_window_get_size`), with the content sub-surface in `set_sync` and swap interval 0, and waits for the swap before returning so GTK's commit carries geometry and content together. Mesa applies `wl_egl_window_resize` only while no back buffer is acquired — push it before `eglMakeCurrent`, never after. The in-frame path is **watched**: GTK only paints while the compositor feeds GDK's frame clock, and Mutter sends no frame callback to a toplevel fully covered by its own opaque content sub-surface (maximized / tiled, no shadow ring) — so a `queue_draw` unanswered for 50 ms (`IN_FRAME_DRAW_GRACE_NS`, watchdog redraw via `DelayScheduler`) drops the burst back to the event-loop render path, and the burst's end (`endResizeBurstIfStale`) runs from `onRedrawRequested` too, never only from a render. Two more rules from the same finding: the in-frame path is never armed while the window is maximized / tiled / fullscreen (`parentObscured()`), and the content's opaque region (`nativeSetOpaqueRegion`) always leaves its **bottom row** out — a toplevel fully covered by an opaque subsurface is culled by Mutter, gets no frame callback, GDK's frame clock freezes and with it the flush-events phase that delivers pointer motion (GDK3 holds a lone motion event until that phase): the app renders at full rate but hover and drags only move when another event arrives

**GTK frame callbacks on the EGL child.** A visible content subsurface can keep
presenting while the compositor withholds the covered parent's callbacks.
The bottom-row workaround remains in place. On GTK 3.24 with the Wayland
frame callback API, the toplevel also registers its child with GDK. A wrapper
on GDK's default queue keeps the clock callbacks on the GTK thread. Its
after-paint handler commits the child so the frame request reaches the
compositor even when Compose has no new buffer. GTK still owns the parent.
Popups and X11 skip this registration.

The swap thread requests its own callback and swaps under the same mutex.
GTK uses a try-lock and coalesces retries into one timeout, so it never waits
on a swap that needs GTK to dispatch events. Teardown joins the swap thread,
cancels the timeout and unregisters the surface before destroying it.

When a window moves between monitors, the old buffer may still be attached
when GTK commits the child after painting. A 101 × 61 buffer at scale 1, for
example, cannot be committed at scale 2. Resize keeps the requested scale
local until `present_buffer` sends it under the swap mutex. If the swap fails,
the swap thread restores the previous scale before releasing the mutex and
retries the requested scale with the next buffer. The EGL pacing test covers
an intervening GTK commit, a failed swap and a retry with damage.

To exercise the original symptom on Mutter, run a native Wayland
`DecoratedWindow` containing a full-size `Box` with
`Modifier.onPointerEvent(PointerEventType.Move) { println(it.changes.first().position) }`.
Maximize the window, move the pointer over the content without pressing a
button, then stop. Compare the last reported position with a subsequent
click. With a stalled GTK clock the last isolated move is delivered only
when another event arrives. With the child callback the move should arrive
without a click. Also repeat after unmaximizing, hiding and showing the
window. The native pacing test simulates a paint during a swap and checks
that the deferred child commit cannot consume the swap's callback.

**Wayland vsync is our own frame-callback wait, not `eglSwapInterval(1)` (#958).** Mesa's interval-1 `eglSwapBuffers` waits for the previous frame's `wl_surface.frame` with no timeout, and a compositor withholds those from a surface it does not show while the toplevel stays "visible" to GTK and to Nucleus: scrolled off-screen on niri, fully covered on Mutter. `frameDeferred` only skips windows Nucleus knows are minimized, so such a window kept rendering and its `TaoSwapThread` parked inside the driver until the window came back; on niri a second window's `nativeAttachWayland` / `nativeDetach` on the event-loop thread then hung behind it. So `nucleus_tao_egl.c` keeps EGL at interval 0 on Wayland, and `nativePresent` / `nativePresentWithDamage` pace themselves (`wl_pace_present`): wait for the previous frame's callback on a queue of the attachment's own, ask for the next one (double-buffered, carried by the swap's commit), swap. The wait gives up after `WL_FRAME_CALLBACK_TIMEOUT_MS` (200 ms: a hidden window presents ~5 times a second, so its content is current when it comes back; those presents keep the one pending callback and request no new one, since a `wl_callback` cannot be cancelled and the compositor would answer the whole pile at once on restore, overflowing the connection, #1126) and `nativeWakePresent` (an eventfd, signalled by `SwapThread.shutdownAndJoin`) ends it at once, so teardown never waits on the compositor. `nativeSetSwapInterval` on Wayland turns the wait on and off (resize burst, popups at 0) instead of touching EGL. The wait uses libwayland's multi-reader protocol (`prepare_read_queue`, `poll` on the display fd and the eventfd, `read_events` or `cancel_read`), so GDK and Mesa keep reading the same socket. Interval 0 also keeps Mesa off the FIFO / commit-timing path everywhere, not only for popups. Fixture: `examples/wayland-swap-stall-demo` (a covered window that keeps redrawing; its rendered-frame count froze before, climbs at the timeout's pace after; `-Dswapstall.trigger=manual` on niri). Test: `window-runtime/src/test/native/linux/nucleus_tao_egl_pacing_test.c`.

**The flush between the render thread and the swap thread is ours, not EGL's.** The window's context changes threads twice per frame, and EGL flushes a context when it is released. On NVIDIA's proprietary driver (620.70.06) the `eglMakeCurrent` after such a release was measured busy-waiting for 0.65 to 0.8 ms of CPU in an app playing 60 fps video (0.14 to 0.28 ms in bare test programs), against about 0.02 ms with that flush turned off. Both halves are needed: an explicit `glFlush` with EGL's flush still on saves nothing, and no flush at all left the window blank after a resize. So where the display has `EGL_KHR_context_flush_control` and `glFlush` resolves, `create_gl_context` asks for `EGL_CONTEXT_RELEASE_BEHAVIOR_NONE_KHR` (a driver that refuses it gets the same context with EGL's own flush), and `nucleus_tao_egl_flush_current` calls `glFlush` before the bridge hands a context over or replaces it. New native code that hands the window's context to another thread has to call it too. `NUCLEUS_TAO_FLUSH_CONTROL=0` (environment variable, read once per process) goes back to EGL's flush and drops the explicit one. Test: `window-runtime/src/test/native/linux/nucleus_tao_egl_flush_test.c`.
