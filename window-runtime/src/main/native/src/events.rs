// User events posted from JNI calls into the Tao event loop, plus the wire
// constants and dispatch helpers that bridge native events back to Kotlin.

use jni::objects::JValue;
use jni::sys::{jint, jlong, JNI_FALSE, JNI_TRUE};

use tao::event::{DeviceId, MouseButton};
use tao::keyboard::ModifiersState;
use tao::window::WindowId;

use crate::state::{EVENT_CALLBACK, JAVA_VM, WINDOWS};

// ── Modifier bitmask (mirrors `TaoModifierMask` on the JVM side) ──────────

pub(crate) const MOD_MASK_SHIFT: i32 = 1 << 0;
pub(crate) const MOD_MASK_CONTROL: i32 = 1 << 1;
pub(crate) const MOD_MASK_ALT: i32 = 1 << 2;
// Mirrors `TaoModifierMask.META`. Only set on macOS (Cmd); on Windows/Linux the
// super key is never mapped to Meta, so this is unused there.
#[allow(dead_code)]
pub(crate) const MOD_MASK_META: i32 = 1 << 3;

pub(crate) fn pack_modifiers(state: ModifiersState) -> i32 {
    let mut m = 0;
    if state.shift_key() {
        m |= MOD_MASK_SHIFT;
    }
    if state.control_key() {
        m |= MOD_MASK_CONTROL;
    }
    if state.alt_key() {
        m |= MOD_MASK_ALT;
    }
    // macOS only: Cmd is `super_key` and IS the primary shortcut modifier.
    #[cfg(target_os = "macos")]
    if state.super_key() {
        m |= MOD_MASK_META;
    }
    #[cfg(not(target_os = "macos"))]
    {
        // Windows: the Win key is an OS-level key, never an app shortcut
        // modifier — AWT's GetJavaModifiers ignores VK_LWIN/VK_RWIN, so the JNI
        // backend never sets Meta. Mapping it caused a phantom Cmd/Meta after a
        // Win+Space layout switch (the shell hotkey leaves the Win key reported
        // "down"), so Hebrew א (physical T) read as Cmd+T → new tab.
        // Linux/Wayland: super_key() also latches true permanently on some
        // compositors. Never map super → Meta off macOS.
        let _ = state.super_key();
    }
    m
}

/// Modifier bits to attach to a key event at dispatch time.
///
/// On Windows we read the live hardware state with `GetAsyncKeyState`, matching
/// what AWT's `GetJavaModifiers` reports — Ctrl, Shift, Alt only. Two reasons we
/// don't use the cached `ModifiersChanged` snapshot or report Meta:
///   - `GetKeyState`/winit's cache misses the **Ctrl** key-up during a
///     Ctrl+Shift layout switch (the keyup is consumed by the OS hotkey), so
///     Ctrl stays stuck and a plain key reads as Ctrl+<key>. The async state
///     reflects the real physical key, so it doesn't latch.
///   - We never set **Meta**: on Windows the Win key is an OS-level key, never
///     an app shortcut modifier, and AWT ignores VK_LWIN/VK_RWIN (which is why
///     the JNI backend has no bug here). Reporting it latched a phantom
///     Cmd/Meta after a Win+Space switch (the shell hotkey leaves VK_LWIN stuck
///     "down" even in `GetAsyncKeyState`), so Hebrew א (physical T) read as
///     Cmd+T → new tab.
///
/// On other platforms we keep the cached `ModifiersChanged` snapshot, which
/// Tao delivers reliably (macOS flagsChanged, Linux GTK modifier mask).
#[cfg(target_os = "windows")]
pub(crate) fn current_modifier_bits() -> i32 {
    #[link(name = "user32")]
    extern "system" {
        fn GetAsyncKeyState(n_virt_key: i32) -> i16;
    }
    const VK_SHIFT: i32 = 0x10;
    const VK_CONTROL: i32 = 0x11;
    const VK_MENU: i32 = 0x12; // Alt
                               // High-order bit set means the key is currently physically down.
    let down = |vk: i32| unsafe { (GetAsyncKeyState(vk) as u16) & 0x8000 != 0 };
    let mut m = 0;
    if down(VK_SHIFT) {
        m |= MOD_MASK_SHIFT;
    }
    if down(VK_CONTROL) {
        m |= MOD_MASK_CONTROL;
    }
    if down(VK_MENU) {
        m |= MOD_MASK_ALT;
    }
    m
}

#[cfg(not(target_os = "windows"))]
pub(crate) fn current_modifier_bits() -> i32 {
    crate::state::CURRENT_MODIFIERS
        .lock()
        .map(|g| *g)
        .unwrap_or(0)
}

// Cursor position is reported in physical pixels via integers to keep the JNI
// signature uniform with the other event payloads (jint × 2). We multiply by a
// fixed scale factor (1024) to preserve sub-pixel precision on retina displays.
pub(crate) const CURSOR_FIXED_SCALE: f64 = 1024.0;

// ── Event codes mirrored on the Kotlin side ───────────────────────────────

pub(crate) const EVENT_LAUNCHED: jint = 1;
pub(crate) const EVENT_RESIZED: jint = 2;
pub(crate) const EVENT_CLOSE_REQUESTED: jint = 3;
pub(crate) const EVENT_DESTROYED: jint = 4;
pub(crate) const EVENT_REDRAW_REQUESTED: jint = 5;
pub(crate) const EVENT_FOCUSED: jint = 6;
pub(crate) const EVENT_UNFOCUSED: jint = 7;
pub(crate) const EVENT_SCALE_FACTOR_CHANGED: jint = 8; // scale * 1000 packed in `a`
pub(crate) const EVENT_MINIMIZED: jint = 9; // a = 1 when minimized (iconified), 0 when restored
pub(crate) const EVENT_CURSOR_MOVED: jint = 10; // a = x * 1024, b = y * 1024 (physical)
pub(crate) const EVENT_CURSOR_LEFT: jint = 11;
pub(crate) const EVENT_MOUSE_DOWN: jint = 12; // a = button code
pub(crate) const EVENT_MOUSE_UP: jint = 13; // a = button code
pub(crate) const EVENT_KEY_DOWN: jint = 14;
pub(crate) const EVENT_KEY_UP: jint = 15;
// Synthetic "typed character" event: corresponds to AWT's KEY_TYPED, fired
// once per Unicode scalar of the text Cocoa hands to us via insertText: /
// `WindowEvent::ReceivedImeText`. Compose's `BasicTextField` ignores key-down
// events without `isTypedEvent` for character insertion, so we must produce
// these separately from the physical KEY_DOWN.
pub(crate) const EVENT_KEY_TYPED: jint = 19;
// Fired once per Tao event-loop iteration after all in-flight events have
// been processed. Drives the JVM-side coroutine dispatcher pump
// (`TaoMainDispatcher`) so the Compose Recomposer can apply changes between
// platform events without spawning a worker thread.
pub(crate) const EVENT_MAIN_EVENTS_CLEARED: jint = 20;
// `a` and `b` carry x/y in physical pixels. Logical conversion is done on
// the JVM side using the cached scale factor.
pub(crate) const EVENT_MOVED: jint = 21;
pub(crate) const EVENT_WINDOW_READY: jint = 16; // a = width, b = height (logical)

// Scroll deltas come either as line counts (mouse wheel) or precise deltas
// (trackpad, smooth-scroll mice). Compose's `MacOSCocoaConfig` (cf.
// compose-multiplatform-core) expects each kind to be shaped like AWT
// `MouseWheelEvent.preciseWheelRotation`, which has different scaling: lines
// map ≈ 1 notch, precise deltas map ≈ scrollingDelta/10. We split the event
// code so the JVM side can apply the right factor. Both carry tao's sign
// (positive = content moves down / right, i.e. AppKit's); the JVM negates.
pub(crate) const EVENT_SCROLL_LINE: jint = 17; // a = dx * SCROLL_FIXED_SCALE, b = dy * SCROLL_FIXED_SCALE

// a/b = LOGICAL points (AppKit `scrollingDelta*`) * SCROLL_FIXED_SCALE — the
// vendored tao (patch 0007) leaves `PixelDelta` in points because AWT never
// applies the display scale to `preciseWheelRotation` (Nucleus #653).
pub(crate) const EVENT_SCROLL_PIXEL: jint = 18;
// Trackpad scroll gesture phases (`EventCallback.onScrollGesture`); mirror
// Kotlin `TaoScrollGesturePhase`. A precise scroll that belongs to a gesture
// (AppKit `phase` / `momentumPhase` set) takes this callback instead of
// EVENT_SCROLL_PIXEL so the JVM can surface it as Compose Pan events (#654).
pub(crate) const SCROLL_GESTURE_BEGAN: jint = 0;
pub(crate) const SCROLL_GESTURE_CHANGED: jint = 1;
pub(crate) const SCROLL_GESTURE_ENDED: jint = 2;
pub(crate) const SCROLL_GESTURE_CANCELLED: jint = 3;
pub(crate) const SCROLL_GESTURE_MOMENTUM_BEGAN: jint = 4;
pub(crate) const SCROLL_GESTURE_MOMENTUM_CHANGED: jint = 5;
pub(crate) const SCROLL_GESTURE_MOMENTUM_ENDED: jint = 6;
pub(crate) const SCROLL_GESTURE_MAY_BEGIN: jint = 7;
// AWT: one wheel line is one unit of `preciseWheelRotation`, one point of a
// precise delta is a tenth of one — so a gesture step that arrives in lines is
// scaled to its point equivalent before it joins the (point-shaped) gesture wire.
pub(crate) const AWT_LINE_TO_POINTS: f64 = 10.0;
pub(crate) const EVENT_MODIFIERS_CHANGED: jint = 22;
// Linux only. Dispatched synchronously on the event-loop thread right
// BEFORE the GTK window is hidden, so the JVM can suspend its EGL rendering
// first — on Wayland `gtk_widget_hide` destroys the parent `wl_surface`
// while the render loop keeps committing to the owned subsurface, which
// trips a fatal protocol error (GDK "Error 71").
#[cfg(target_os = "linux")]
pub(crate) const EVENT_WILL_HIDE: jint = 23;
// Linux only. Dispatched synchronously right AFTER the GTK window is shown
// again (GDK surface re-created), so the JVM can re-attach its EGL rendering.
#[cfg(target_os = "linux")]
pub(crate) const EVENT_SHOWN: jint = 24;
// Windows only. Fired on WM_ENTERSIZEMOVE (`a = 1`) and WM_EXITSIZEMOVE
// (`a = 0`) so the embedder can drop VSync during the OS modal resize/move
// loop — see `on_tao_size_move`.
#[cfg(target_os = "windows")]
pub(crate) const EVENT_SIZE_MOVE: jint = 25;
pub(crate) const EVENT_QUIT_REQUESTED: jint = 26;
// Linux/Wayland only. `a = 1` when the compositor answered the window's
// decoration request with "no decorations" or "mine" (KWin's server-decoration
// `none` / `server`, #816), `0` when it allows client decorations again. See `server_decoration.rs`.
#[cfg(target_os = "linux")]
pub(crate) const EVENT_DECORATIONS_SUPPRESSED: jint = 27;
// `a` = POINTER_KIND_*: the tool behind the cursor / button events that
// follow (#827). Sent only when it changes, right before the first event of
// the new tool, so the JVM keeps it as state like the modifiers. Linux: GDK
// names a tablet pen or eraser as the source of its events; macOS: mouse
// events with the `TabletPoint` subtype, the tool named by proximity.
// Windows reports a pen through WM_POINTER as a touch, so its kind rides
// with each `dispatch_touch_input` instead (`POINTER_KIND_TOUCH` = a finger).
pub(crate) const EVENT_POINTER_KIND: jint = 28;
pub(crate) const POINTER_KIND_MOUSE: jint = 0;
pub(crate) const POINTER_KIND_STYLUS: jint = 1;
pub(crate) const POINTER_KIND_ERASER: jint = 2;
pub(crate) const POINTER_KIND_TOUCH: jint = 3;

// Sub-pixel precision through the JNI int payload.
pub(crate) const SCROLL_FIXED_SCALE: f64 = 100.0;

// Trackpad gesture wire encoding (macOS only). The Rust dispatcher forwards
// these values verbatim from `macos/touchpad_gestures.m` to the JVM, where
// `TaoTrackpadGesture` / `TaoTrackpadPhase` decode them. The constants are
// kept here for documentation; `#[allow(dead_code)]` because the Rust path
// never matches against them — only the C side and Kotlin side do.
#[allow(dead_code)]
pub(crate) const TRACKPAD_GESTURE_MAGNIFY: jint = 0;
#[allow(dead_code)]
pub(crate) const TRACKPAD_GESTURE_ROTATE: jint = 1;
#[allow(dead_code)]
pub(crate) const TRACKPAD_GESTURE_SMART_MAGNIFY: jint = 2;

#[allow(dead_code)]
pub(crate) const TRACKPAD_PHASE_BEGAN: jint = 0;
#[allow(dead_code)]
pub(crate) const TRACKPAD_PHASE_CHANGED: jint = 1;
#[allow(dead_code)]
pub(crate) const TRACKPAD_PHASE_ENDED: jint = 2;
#[allow(dead_code)]
pub(crate) const TRACKPAD_PHASE_CANCELLED: jint = 3;

// Magnify deltas are small floats (≈0.01..0.5 per event); rotate deltas are
// degrees. A 10 000× fixed scale keeps four decimal places and stays in i32
// range for any plausible cumulative gesture magnitude.
#[allow(dead_code)]
pub(crate) const TRACKPAD_VALUE_FIXED_SCALE: f64 = 10_000.0;

// ── Touch event wire encoding ─────────────────────────────────────────────
//
// On Linux, touchscreen events are intercepted by `platform/linux/touch.rs`
// from GTK 3 (`GdkEventTouch`) and forwarded through a per-window callback
// that sends the *full* set of currently-down pointers on every event.
//
// On Windows, Tao itself emits `WindowEvent::Touch` (via WM_POINTER /
// WM_TOUCH — `RegisterTouchWindow` is enabled by default in Tao 0.35), so
// we dispatch one *per-finger* event through `dispatch_touch_input` and let
// the JVM side aggregate the active set before calling `sendPointerEvent`.
// `phase` uses the same constants as the Linux multi-finger path so the
// JVM-side enum (`TaoTouchEvent`) is shared.

pub(crate) const TOUCH_EVENT_PRESS: jint = 0;
pub(crate) const TOUCH_EVENT_MOVE: jint = 1;
pub(crate) const TOUCH_EVENT_RELEASE: jint = 2;
pub(crate) const TOUCH_EVENT_CANCEL: jint = 3;

// Force is reported as a unit-interval value [0.0, 1.0] when the platform
// supports it (Windows 8+ via WM_POINTER's pressure field), or `-1` when
// unknown (no pressure-capable digitizer). Fixed scale × 10 000 keeps four
// decimal places — same convention as `TRACKPAD_VALUE_FIXED_SCALE`.
pub(crate) const TOUCH_FORCE_FIXED_SCALE: f64 = 10_000.0;
#[allow(dead_code)]
pub(crate) const TOUCH_FORCE_UNKNOWN: jint = -1;

pub(crate) const MOUSE_BUTTON_LEFT: jint = 0;
pub(crate) const MOUSE_BUTTON_RIGHT: jint = 1;
pub(crate) const MOUSE_BUTTON_MIDDLE: jint = 2;
pub(crate) const MOUSE_BUTTON_BACK: jint = 3;
pub(crate) const MOUSE_BUTTON_FORWARD: jint = 4;
pub(crate) const MOUSE_BUTTON_OTHER: jint = 5;

// Raw `MouseButton::Other(n)` numbers tao reports for the back / forward side
// buttons: `XBUTTON1` / `XBUTTON2` on Windows, X11/GDK buttons 8 / 9 on Linux,
// `NSEvent.buttonNumber` 3 / 4 on macOS.
#[cfg(target_os = "windows")]
const OTHER_BACK: u16 = 1;
#[cfg(target_os = "windows")]
const OTHER_FORWARD: u16 = 2;
#[cfg(target_os = "macos")]
const OTHER_BACK: u16 = 3;
#[cfg(target_os = "macos")]
const OTHER_FORWARD: u16 = 4;
#[cfg(not(any(target_os = "windows", target_os = "macos")))]
const OTHER_BACK: u16 = 8;
#[cfg(not(any(target_os = "windows", target_os = "macos")))]
const OTHER_FORWARD: u16 = 9;

// ── User events posted from JNI calls into the event loop ─────────────────

#[derive(Debug)]
pub(crate) enum UserEvent {
    /// No-op wakeup: posted by the JVM-side `TaoMainDispatcher.dispatch()` so a
    /// blocked `ControlFlow::Wait` loop returns immediately and `MainEventsCleared`
    /// fires, draining the dispatcher queue. Without this, coroutines posted
    /// while no OS event is pending (e.g. before any window is created) sit in
    /// the queue forever and the JVM hangs in `nativeRunBlocking`.
    Wake,
    CreateWindow {
        handle: u64,
        title: String,
        width: f64,
        height: f64,
        decorations: bool,
        resizable: bool,
        visible: bool,
        // Initial maximized state, applied via `WindowBuilder::with_maximized`
        // BEFORE the window is mapped. On Linux/Wayland a post-creation
        // `set_maximized(true)` races the compositor's first xdg_toplevel
        // configure handshake — the window appears at the requested logical
        // size for one frame, then snaps to maximized (cf. tao docs:
        // "Linux: most size methods like maximized are async"). Setting it
        // at builder time avoids the glitch entirely.
        maximized: bool,
        // Linux only: when non-zero, the handle of an existing window this
        // window should be a GTK_WINDOW_POPUP transient child of. On Wayland
        // GDK maps such windows as `wl_subsurface`s of the parent — the only
        // window kind a client can freely position under xdg-shell. Used for
        // cursor-following overlays (drag ghosts). Ignored on other platforms.
        popup_of: u64,
        // Windows: keep the window off the taskbar and the Alt+Tab switcher
        // (`WindowBuilderExtWindows::with_skip_taskbar` — sets
        // WS_EX_TOOLWINDOW via tao's WindowFlags so it survives every style
        // rewrite). Must be a builder-time attribute: a post-creation style
        // poke is clobbered by tao's apply_diff on the next state change.
        // Linux: GTK skip-taskbar/skip-pager hints
        // (`WindowBuilderExtUnix::with_skip_taskbar`) — effective on X11 and
        // XWayland, ignored on native Wayland. Ignored on macOS (Dock hiding
        // goes through the activation policy).
        skip_taskbar: bool,
        // Full-window per-pixel transparency (#416). Maps to tao's
        // `WindowBuilder::with_transparent(true)` so alpha-0 pixels composite
        // the desktop. Linux always requests an ARGB visual for EGL regardless
        // of this flag (canonical visual); the flag still controls whether the
        // host starts with an alpha-0 clear and keeps the top-level non-opaque.
        transparent: bool,
        // Drop shadow for borderless windows. Windows:
        // `with_undecorated_shadow` (DWM + outer-rect inset). macOS:
        // `with_has_shadow` (NSWindow). Linux: yaru.dart-style hidden-titlebar
        // CSD (`with_csd_hidden_titlebar`, Wayland only). False for borderless
        // overlays.
        undecorated_shadow: bool,
        // Linux: put this window on an X11 screen even when the process runs
        // on native Wayland, so it can use the window-management features
        // Wayland has no protocol for (stacking, programmatic positioning,
        // workspace stickiness). Ignored elsewhere, and already satisfied when
        // the process is an X11/XWayland client.
        force_x11: bool,
        // The platform decorates the window (#841): Linux skips tao's custom
        // Wayland header bar so GTK negotiates KWin server-side decorations or
        // draws its own default title bar. Windows and macOS need only
        // `decorations`; their chrome is configured from Kotlin.
        system_decorations: bool,
    },
    SetVisible {
        handle: u64,
        visible: bool,
    },
    SetTitle {
        handle: u64,
        title: String,
    },
    RequestRedraw {
        handle: u64,
    },
    RequestClose {
        handle: u64,
    },
    SetMaximized {
        handle: u64,
        maximized: bool,
    },
    SetResizable {
        handle: u64,
        resizable: bool,
    },
    SetMinimizable {
        handle: u64,
        minimizable: bool,
    },
    SetMaximizable {
        handle: u64,
        maximizable: bool,
    },
    SetMinimized {
        handle: u64,
        minimized: bool,
    },
    /// Posted by the platform minimize hook (Windows WM_SIZE / macOS window
    /// delegate / Linux GTK window-state-event). Carries the tao WindowId so the
    /// loop can resolve our handle and dispatch EVENT_MINIMIZED at a safe point —
    /// never from inside the WndProc, the AppKit delegate, or the GTK signal
    /// callback. See `on_tao_minimized`.
    #[cfg(any(target_os = "windows", target_os = "macos", target_os = "linux"))]
    MinimizedChanged {
        window_id: tao::window::WindowId,
        minimized: bool,
    },
    SetAlwaysOnTop {
        handle: u64,
        always_on_top: bool,
    },
    SetAlwaysOnBottom {
        handle: u64,
        always_on_bottom: bool,
    },
    SetFocusable {
        handle: u64,
        focusable: bool,
    },
    SetIgnoreCursorEvents {
        handle: u64,
        ignore: bool,
    },
    SetVisibleOnAllWorkspaces {
        handle: u64,
        visible: bool,
    },
    Focus {
        handle: u64,
        /// xdg-activation token handed out by the compositor (a portal global
        /// shortcut, a notification action, …), or `None` (#739).
        activation_token: Option<String>,
    },
    SetMinInnerSize {
        handle: u64,
        // Negative width/height means "clear the minimum".
        width: f64,
        height: f64,
    },
    SetMaxInnerSize {
        handle: u64,
        // Negative width/height means "clear the maximum".
        width: f64,
        height: f64,
    },
    SetWindowIcon {
        handle: u64,
        // RGBA pixel buffer, row-major (straight alpha on Windows, premultiplied
        // elsewhere). Empty `pixels` clears.
        width: u32,
        height: u32,
        pixels: Vec<u8>,
    },
    /// The big (`ICON_BIG`) window icon, same pixel buffer as `SetWindowIcon`.
    #[cfg(target_os = "windows")]
    SetTaskbarIcon {
        handle: u64,
        width: u32,
        height: u32,
        pixels: Vec<u8>,
    },
    SetInnerSize {
        handle: u64,
        width: f64,
        height: f64,
    },
    SetOuterPosition {
        handle: u64,
        x: f64,
        y: f64,
        /// Its rank among the window's moves, see `outer_moves`.
        number: u64,
    },
    /// Linux: anchor a popup overlay at a logical point of its parent so GDK
    /// maps it as a compositor-positioned `xdg_popup` (see `popup_anchor`).
    PopupAnchor {
        handle: u64,
        x: i32,
        y: i32,
        width: i32,
        height: i32,
        shadow_left: i32,
        shadow_top: i32,
        shadow_right: i32,
        shadow_bottom: i32,
    },
    SetFullscreen {
        handle: u64,
        fullscreen: bool,
    },
    // Posted by the macOS quit paths only (Cmd-Q, `-[TaoApp terminate:]`).
    /// Ticks a window's DirectManipulation viewport and delivers what it
    /// reported (#706). Posted by the window procedure (hit test, pump timer)
    /// and the viewport's own callbacks, so the delivery to the JVM happens in
    /// the loop closure, never nested in a window procedure.
    #[cfg(target_os = "windows")]
    DirectManipulationTick {
        handle: u64,
    },
    #[cfg_attr(not(target_os = "macos"), allow(dead_code))]
    QuitRequested,
    // A Windows session-end query that could not call into Kotlin from inside
    // the window procedure (#751), asked again from the loop.
    #[cfg(target_os = "windows")]
    QueryEndSession,
    // A Windows session-end cancel that arrived inside a nested pump, delivered
    // from the loop (#751).
    #[cfg(target_os = "windows")]
    SessionEndCancelled,
    Exit,
}

// ── Dispatch helpers ──────────────────────────────────────────────────────

pub(crate) fn dispatch(handle: u64, code: jint, a: jint, b: jint) {
    let Some(vm) = JAVA_VM.get() else { return };
    let Ok(guard) = EVENT_CALLBACK.lock() else {
        return;
    };
    let Some(callback) = guard.as_ref() else {
        return;
    };
    let Ok(mut env) = vm.attach_current_thread_permanently() else {
        return;
    };
    let _ = env.call_method(
        callback.as_obj(),
        "onEvent",
        "(JIII)V",
        &[
            JValue::Long(handle as jlong),
            JValue::Int(code),
            JValue::Int(a),
            JValue::Int(b),
        ],
    );
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_describe();
        let _ = env.exception_clear();
    }
}

#[allow(clippy::too_many_arguments)]
pub(crate) fn dispatch_key(
    handle: u64,
    type_code: jint,
    vk_code: jint,
    location: jint,
    modifiers: jint,
    code_point: jint,
    repeat: bool,
) {
    let Some(vm) = JAVA_VM.get() else { return };
    let Ok(guard) = EVENT_CALLBACK.lock() else {
        return;
    };
    let Some(callback) = guard.as_ref() else {
        return;
    };
    let Ok(mut env) = vm.attach_current_thread_permanently() else {
        return;
    };
    let _ = env.call_method(
        callback.as_obj(),
        "onKeyEvent",
        "(JIIIIIZ)V",
        &[
            JValue::Long(handle as jlong),
            JValue::Int(type_code),
            JValue::Int(vk_code),
            JValue::Int(location),
            JValue::Int(modifiers),
            JValue::Int(code_point),
            JValue::Bool(if repeat { JNI_TRUE } else { JNI_FALSE }),
        ],
    );
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_describe();
        let _ = env.exception_clear();
    }
}

/// Calls an `EventCallback` method whose first two arguments are the window
/// handle and a string, plus any [extra] trailing arguments.
fn dispatch_ime_string_with(
    handle: u64,
    method: &str,
    signature: &str,
    text: &str,
    extra: &[jlong],
) {
    let Some(vm) = JAVA_VM.get() else { return };
    let Ok(guard) = EVENT_CALLBACK.lock() else {
        return;
    };
    let Some(callback) = guard.as_ref() else {
        return;
    };
    let Ok(mut env) = vm.attach_current_thread_permanently() else {
        return;
    };
    let Ok(jstr) = env.new_string(text) else {
        return;
    };
    let jobj = jstr.into();
    let mut args = vec![JValue::Long(handle as jlong), JValue::Object(&jobj)];
    args.extend(extra.iter().map(|v| JValue::Long(*v)));
    let _ = env.call_method(callback.as_obj(), method, signature, &args);
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_describe();
        let _ = env.exception_clear();
    }
}

fn dispatch_ime_string(handle: u64, method: &str, text: &str) {
    dispatch_ime_string_with(handle, method, "(JLjava/lang/String;)V", text, &[]);
}

/// IME composition (marked text) update — macOS only. Empty [text] cancels
/// the composition (`unmarkText`). See issue #595.
pub(crate) fn dispatch_ime_preedit(handle: u64, text: &str) {
    dispatch_ime_string(handle, "onImePreedit", text);
}

/// IME composition commit — macOS only. `insertText:` while marked text is
/// active; the JVM replaces the composing region via `commitText` (#595).
pub(crate) fn dispatch_ime_commit(handle: u64, text: &str) {
    dispatch_ime_string(handle, "onImeCommit", text);
}

/// Deletion around the cursor — Linux on Wayland only (#1133). [before] and
/// [after] are Unicode code points, not counting the composition.
pub(crate) fn dispatch_ime_delete_surrounding(handle: u64, before: u32, after: u32) {
    let Some(vm) = JAVA_VM.get() else { return };
    let Ok(guard) = EVENT_CALLBACK.lock() else {
        return;
    };
    let Some(callback) = guard.as_ref() else {
        return;
    };
    let Ok(mut env) = vm.attach_current_thread_permanently() else {
        return;
    };
    let _ = env.call_method(
        callback.as_obj(),
        "onImeDeleteSurrounding",
        "(JII)V",
        &[
            JValue::Long(handle as jlong),
            JValue::Int(before.min(i32::MAX as u32) as jint),
            JValue::Int(after.min(i32::MAX as u32) as jint),
        ],
    );
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_describe();
        let _ = env.exception_clear();
    }
}

/// Replacement commit — macOS only (#611/#612). `insertText:` with a valid
/// `replacementRange` outside a composition (the press-and-hold accent
/// picker). [start] / [length] are UTF-16 offsets in the document-absolute
/// space the JVM pushed through `nativeSetImeDocument`.
pub(crate) fn dispatch_ime_replace_commit(handle: u64, text: &str, start: u64, length: u64) {
    dispatch_ime_string_with(
        handle,
        "onImeReplaceCommit",
        "(JLjava/lang/String;JJ)V",
        text,
        &[start as jlong, length as jlong],
    );
}

/// Trackpad scroll gesture (macOS): `EventCallback.onScrollGesture`. [phase]
/// is one of the `SCROLL_GESTURE_*` codes; the deltas are LOGICAL points
/// (AppKit `scrollingDelta*`, tao's sign) × SCROLL_FIXED_SCALE, like
/// EVENT_SCROLL_PIXEL.
pub(crate) fn dispatch_scroll_gesture(handle: u64, phase: jint, dx_fixed: jint, dy_fixed: jint) {
    let Some(vm) = JAVA_VM.get() else { return };
    let Ok(guard) = EVENT_CALLBACK.lock() else {
        return;
    };
    let Some(callback) = guard.as_ref() else {
        return;
    };
    let Ok(mut env) = vm.attach_current_thread_permanently() else {
        return;
    };
    let _ = env.call_method(
        callback.as_obj(),
        "onScrollGesture",
        "(JIII)V",
        &[
            JValue::Long(handle as jlong),
            JValue::Int(phase),
            JValue::Int(dx_fixed),
            JValue::Int(dy_fixed),
        ],
    );
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_describe();
        let _ = env.exception_clear();
    }
}

/// Raw DirectManipulation viewport stream (#706) — see
/// `EventCallback.onDirectManipulation`. Transform and focal point are
/// client-area physical pixels.
#[cfg(target_os = "windows")]
#[allow(clippy::too_many_arguments)]
pub(crate) fn dispatch_direct_manipulation(
    handle: u64,
    kind: jint,
    current: jint,
    previous: jint,
    scale: f32,
    offset_x: f32,
    offset_y: f32,
    focal_x: f32,
    focal_y: f32,
) {
    let Some(vm) = JAVA_VM.get() else { return };
    let Ok(guard) = EVENT_CALLBACK.lock() else {
        return;
    };
    let Some(callback) = guard.as_ref() else {
        return;
    };
    let Ok(mut env) = vm.attach_current_thread_permanently() else {
        return;
    };
    let _ = env.call_method(
        callback.as_obj(),
        "onDirectManipulation",
        "(JIIIFFFFF)V",
        &[
            JValue::Long(handle as jlong),
            JValue::Int(kind),
            JValue::Int(current),
            JValue::Int(previous),
            JValue::Float(scale),
            JValue::Float(offset_x),
            JValue::Float(offset_y),
            JValue::Float(focal_x),
            JValue::Float(focal_y),
        ],
    );
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_describe();
        let _ = env.exception_clear();
    }
}

#[allow(clippy::too_many_arguments, dead_code)]
pub(crate) fn dispatch_trackpad_gesture(
    handle: u64,
    kind: jint,
    phase: jint,
    x_fixed: jint,
    y_fixed: jint,
    value_fixed: jint,
) {
    let Some(vm) = JAVA_VM.get() else { return };
    let Ok(guard) = EVENT_CALLBACK.lock() else {
        return;
    };
    let Some(callback) = guard.as_ref() else {
        return;
    };
    let Ok(mut env) = vm.attach_current_thread_permanently() else {
        return;
    };
    let _ = env.call_method(
        callback.as_obj(),
        "onTrackpadGesture",
        "(JIIIII)V",
        &[
            JValue::Long(handle as jlong),
            JValue::Int(kind),
            JValue::Int(phase),
            JValue::Int(x_fixed),
            JValue::Int(y_fixed),
            JValue::Int(value_fixed),
        ],
    );
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_describe();
        let _ = env.exception_clear();
    }
}

/// Per-finger touch dispatch. Fired from the Tao event loop on Windows for
/// every `WindowEvent::Touch`. The JVM side aggregates the active pointer
/// set; we keep no state on the Rust side so a finger id is forwarded
/// verbatim — Tao's contract guarantees a fresh id stream after `Ended`.
#[allow(clippy::too_many_arguments, dead_code)]
pub(crate) fn dispatch_touch_input(
    handle: u64,
    phase: jint,
    id: u64,
    x_fixed: jint,
    y_fixed: jint,
    force_fixed: jint,
    kind: jint,
) {
    let Some(vm) = JAVA_VM.get() else { return };
    let Ok(guard) = EVENT_CALLBACK.lock() else {
        return;
    };
    let Some(callback) = guard.as_ref() else {
        return;
    };
    let Ok(mut env) = vm.attach_current_thread_permanently() else {
        return;
    };
    let _ = env.call_method(
        callback.as_obj(),
        "onTouchInput",
        "(JIJIIII)V",
        &[
            JValue::Long(handle as jlong),
            JValue::Int(phase),
            JValue::Long(id as jlong),
            JValue::Int(x_fixed),
            JValue::Int(y_fixed),
            JValue::Int(force_fixed),
            JValue::Int(kind),
        ],
    );
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_describe();
        let _ = env.exception_clear();
    }
}

pub(crate) fn handle_for(window_id: WindowId) -> Option<u64> {
    let guard = WINDOWS.lock().ok()?;
    let map = guard.as_ref()?;
    map.iter()
        .find(|(_, w)| w.id() == window_id)
        .map(|(h, _)| *h)
}

/// The POINTER_KIND_* of the tool that sent a cursor / button event.
pub(crate) fn pointer_kind_code(device_id: DeviceId) -> jint {
    #[cfg(target_os = "linux")]
    {
        use tao::platform::unix::{DeviceIdExtUnix, PointerSource};
        match device_id.pointer_source() {
            PointerSource::Pen => POINTER_KIND_STYLUS,
            PointerSource::Eraser => POINTER_KIND_ERASER,
            _ => POINTER_KIND_MOUSE,
        }
    }
    #[cfg(target_os = "macos")]
    {
        use tao::platform::macos::{DeviceIdExtMacOS, PointerSource};
        match device_id.pointer_source() {
            PointerSource::Pen => POINTER_KIND_STYLUS,
            PointerSource::Eraser => POINTER_KIND_ERASER,
            _ => POINTER_KIND_MOUSE,
        }
    }
    #[cfg(target_os = "windows")]
    {
        use tao::platform::windows::{DeviceIdExtWindows, PointerSource};
        match device_id.pointer_source() {
            PointerSource::Pen => POINTER_KIND_STYLUS,
            PointerSource::Eraser => POINTER_KIND_ERASER,
            _ => POINTER_KIND_MOUSE,
        }
    }
    #[cfg(not(any(target_os = "linux", target_os = "macos", target_os = "windows")))]
    {
        let _ = device_id;
        POINTER_KIND_MOUSE
    }
}

/// The POINTER_KIND_* of the tool behind a Windows `WindowEvent::Touch`: a
/// pen or its eraser end, else a finger.
pub(crate) fn touch_kind_code(device_id: DeviceId) -> jint {
    match pointer_kind_code(device_id) {
        POINTER_KIND_MOUSE => POINTER_KIND_TOUCH,
        kind => kind,
    }
}

pub(crate) fn mouse_button_code(b: MouseButton) -> jint {
    match b {
        MouseButton::Left => MOUSE_BUTTON_LEFT,
        MouseButton::Right => MOUSE_BUTTON_RIGHT,
        MouseButton::Middle => MOUSE_BUTTON_MIDDLE,
        MouseButton::Other(OTHER_BACK) => MOUSE_BUTTON_BACK,
        MouseButton::Other(OTHER_FORWARD) => MOUSE_BUTTON_FORWARD,
        _ => MOUSE_BUTTON_OTHER,
    }
}
