# Windows `NativeView` pointer replay

`window-runtime` internals. A `NativeView` sits *under* the Compose scene on Windows (a hole punched in the GL surface, see the blending overlay), so the Tao HWND gets the mouse first. `nativeViewPointerInterop` (`NativeView.kt`) replays every pointer event Compose leaves unconsumed onto the embed: `TaoComposeSceneHostWindows.dispatchPointerToNative` / `dispatchScrollToNative` → `NativeTaoWindowsNativeViewBridge.nativeDispatchPointer` / `nativeDispatchScroll` (`nucleus_tao_windows_native_view.c`).

## Two targets

- **A real child HWND** (`hwndHandle != 0`, e.g. an `EDIT`): the message goes to the child. A press is `SendMessageW`ed so the capture the child takes on it can be released straight away (otherwise the child owns every later mouse message and Compose reads as dead); everything else is *posted*, because a child's handler may run a modal loop (an `EDIT` opens its context menu from `WM_RBUTTONUP`) that must not nest inside the Compose dispatch.
- **No HWND** (`hwndHandle == 0`, WebView2 composition hosting): the message is `SendMessageW`ed to the **Tao HWND itself**, for an embedder's subclass of that window to pick up (the WebView2 host feeds its `CompositionController` from there). Subclasses run before Tao's class procedure, so the embedder sees it first.

## The echo, and why it froze the loop

When no subclass consumes the replayed message it falls through to Tao's own `public_window_callback` — from inside the event handler that replayed it. Tao's runner does not re-enter the handler: `send_event` sees the handler taken and **buffers** the event, then `dispatch_buffered_events` hands it out right after the current handler returns. By then the host's `nativePointerRedispatchInFlight` guard (which only covers the synchronous `SendMessageW`) is already cleared, so Compose gets a fresh press over the same view, leaves it unconsumed, and the view replays it again. Press and release alternate forever inside `dispatch_buffered_events`; the loop never returns to its message pump (the watchdog reports "Tao event loop has not pumped messages", main thread inside `nativeDispatchPointer`). Measured: ~30 000 presses in 8 s, zero frames.

**Fix**: the bridge marks the Tao HWND with the window property `NucleusTaoPointerReplay` for the duration of a replay onto it (`begin_parent_replay` / `end_parent_replay`, pointer and wheel alike), and the vendored Tao window procedure drops every `WM_MOUSEFIRST..=WM_MOUSELAST` message that arrives while the property is set (`PATCH(nucleus)` at the top of `public_window_callback`). The embedder's subclass still gets the message; Tao never turns it into an event, buffered or not. A property, not a flag shared across DLLs: the replay (C, `nucleus_tao_windows_native_view.dll`) and the window procedure (Rust, `nucleus_tao.dll`) only share the HWND. Replays onto a real child never set it.

`nativePointerRedispatchInFlight` stays as the Kotlin-side guard of the synchronous path; it can no longer see an echo from Tao, which is the point.

Do not "fix" this by not sending to the parent when there is no child: WebView2's input depends on that send. Embedders no longer need to swallow every mouse message inside a view's rect to keep the loop alive.

**Embedder contract**: a subclass of the Tao window feeds its embed only the messages that arrive while the property is set, and lets every other mouse message through to Tao. A subclass taking raw messages inside the embed's rect runs before Compose, so nothing Compose draws over the embed (or a modifier on it, or a parent's gesture) gets them; `webview`'s WebView2 host did, and its overlays went deaf to every click reaching the Tao window ([webview.md](webview.md), Windows input).

## E2E

`NativeViewWindowlessReplayHeadfulCases` (`-Dnucleus.tao.headful.filter="without an HWND"`): a `NucleusPlatformView.HWnd` returning `0`, nothing subclassing the window, real queued `WM_MOUSEMOVE` / `WM_LBUTTONDOWN` / `WM_LBUTTONUP` / `WM_MOUSEWHEEL` posted to the Tao HWND (`nativeDiagPostMouse`, no Robot, so no cursor contention). Each press, release and notch must reach Compose exactly once and frames must keep coming; a freeze-guard thread halts the suite with a diagnosis if frames stop for 8 s (the driver cannot run on a frozen loop).
