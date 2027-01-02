// Cross-platform JNI exports for window lifecycle and properties.
//
// All of these are thin "post a UserEvent on the loop proxy" or "look up the
// Window in WINDOWS and read state" wrappers. Symbol naming follows the
// package `dev.nucleusframework.window.tao.ffi.NativeTaoBridge`.

use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jdouble, jint, jlong, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

use crate::events::UserEvent;
use crate::outer_moves;
use crate::state::{clear_event_loop_proxy, send_user_event, with_window, JAVA_VM};

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeRunBlocking(
    env: JNIEnv,
    _class: JClass,
    callback: jni::objects::JObject,
) {
    if let Ok(vm) = env.get_java_vm() {
        let _ = JAVA_VM.set(vm);
    }
    if let Ok(global) = env.new_global_ref(&callback) {
        if let Ok(mut guard) = crate::state::EVENT_CALLBACK.lock() {
            *guard = Some(global);
        }
    }
    crate::event_loop::init_windows_map();

    // Tao's NSApplication-backed event loop must run on the macOS main thread.
    // GraalVM native-image binaries packaged via jpackage / Compose Desktop
    // sometimes invoke main() on a JVM worker thread, so we sync-dispatch
    // ourselves onto the main queue when needed. On Windows there's no such
    // constraint — Tao installs its WndProc on whatever thread runs the event
    // loop and the OS message pump works on any thread.
    #[cfg(target_os = "macos")]
    {
        if crate::platform::macos::is_main_thread() {
            crate::event_loop::run_event_loop_blocking();
        } else {
            crate::platform::macos::dispatch_run_event_loop_on_main();
        }
    }
    #[cfg(not(target_os = "macos"))]
    {
        crate::event_loop::run_event_loop_blocking();
    }

    // Event loop has exited (UserEvent::Exit). Drop the Kotlin callback ref so
    // DeleteGlobalRef runs and the JVM can collect it. JAVA_VM stays in its
    // OnceCell — JavaVM is just a pointer wrapper, not a JVM-side resource.
    if let Ok(mut guard) = crate::state::EVENT_CALLBACK.lock() {
        guard.take();
    }
    clear_event_loop_proxy();
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoLinuxIdentityBridge_nativeSetWaylandAppId(
    mut env: JNIEnv,
    _class: JClass,
    app_id: JString,
) {
    #[cfg(target_os = "linux")]
    {
        let app_id: Option<String> = env.get_string(&app_id).ok().map(Into::into);
        if let Ok(mut guard) = crate::platform::linux::WAYLAND_APP_ID.lock() {
            *guard = app_id;
        }
    }
    #[cfg(not(target_os = "linux"))]
    let _ = (&mut env, app_id);
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoLinuxIdentityBridge_nativeSetX11WmClass(
    mut env: JNIEnv,
    _class: JClass,
    wm_class: JString,
) {
    #[cfg(target_os = "linux")]
    {
        let wm_class: Option<String> = env.get_string(&wm_class).ok().map(Into::into);
        if let Ok(mut guard) = crate::platform::linux::X11_WM_CLASS.lock() {
            *guard = wm_class;
        }
    }
    #[cfg(not(target_os = "linux"))]
    let _ = (&mut env, wm_class);
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeCreateWindow(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    title: JString,
    width: jdouble,
    height: jdouble,
    decorations: jboolean,
    resizable: jboolean,
    visible: jboolean,
    maximized: jboolean,
    popup_of: jlong,
    skip_taskbar: jboolean,
    transparent: jboolean,
    undecorated_shadow: jboolean,
    force_x11: jboolean,
    system_decorations: jboolean,
) {
    let title: String = match env.get_string(&title) {
        Ok(s) => s.into(),
        Err(_) => return,
    };
    send_user_event(UserEvent::CreateWindow {
        handle: handle as u64,
        title,
        width,
        height,
        decorations: decorations != JNI_FALSE,
        resizable: resizable != JNI_FALSE,
        visible: visible != JNI_FALSE,
        maximized: maximized != JNI_FALSE,
        popup_of: popup_of as u64,
        skip_taskbar: skip_taskbar != JNI_FALSE,
        transparent: transparent != JNI_FALSE,
        undecorated_shadow: undecorated_shadow != JNI_FALSE,
        force_x11: force_x11 != JNI_FALSE,
        system_decorations: system_decorations != JNI_FALSE,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetVisible(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    visible: jboolean,
) {
    send_user_event(UserEvent::SetVisible {
        handle: handle as u64,
        visible: visible != JNI_FALSE,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetTitle(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    title: JString,
) {
    let title: String = match env.get_string(&title) {
        Ok(s) => s.into(),
        Err(_) => return,
    };
    send_user_event(UserEvent::SetTitle {
        handle: handle as u64,
        title,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetResizable(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    resizable: jboolean,
) {
    send_user_event(UserEvent::SetResizable {
        handle: handle as u64,
        resizable: resizable != JNI_FALSE,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetMinimizable(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    minimizable: jboolean,
) {
    send_user_event(UserEvent::SetMinimizable {
        handle: handle as u64,
        minimizable: minimizable != JNI_FALSE,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetMaximizable(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    maximizable: jboolean,
) {
    send_user_event(UserEvent::SetMaximizable {
        handle: handle as u64,
        maximizable: maximizable != JNI_FALSE,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeRequestRedraw(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    send_user_event(UserEvent::RequestRedraw {
        handle: handle as u64,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeRequestClose(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    send_user_event(UserEvent::RequestClose {
        handle: handle as u64,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeExit(
    _env: JNIEnv,
    _class: JClass,
) {
    send_user_event(UserEvent::Exit);
}

/// Wakes the Tao event loop so a queued `TaoMainDispatcher` block runs on the
/// next tick. Cheap no-op when the loop is already busy.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeWake(
    _env: JNIEnv,
    _class: JClass,
) {
    send_user_event(UserEvent::Wake);
}

/// Brings the window to the foreground and gives it keyboard focus. On Win32
/// this also de-minimizes the window so the foreground activation actually
/// takes effect (a minimized HWND ignores `SetForegroundWindow`).
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeFocus(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    send_user_event(UserEvent::Focus {
        handle: handle as u64,
        activation_token: None,
    });
}

/// [`nativeFocus`] with an xdg-activation token received from the compositor
/// (portal global shortcut, notification action). A Wayland compositor only
/// lets a window take focus with such a token; elsewhere it is ignored (#739).
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeFocusWithActivationToken(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    token: JString,
) {
    let activation_token = if token.is_null() {
        None
    } else {
        env.get_string(&token)
            .ok()
            .map(String::from)
            .filter(|t| !t.is_empty())
    };
    send_user_event(UserEvent::Focus {
        handle: handle as u64,
        activation_token,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeIsAvailable(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    JNI_TRUE
}

/// Starts a native window-drag session.
///
/// On macOS we go through our own ObjC helper rather than `tao::Window::
/// drag_window()` for two reasons (mirrors the JNI backend):
///   1. The helper uses the latched NSLeftMouseDown event, not whichever event
///      AppKit happens to be processing (Tao calls `[NSApp currentEvent]`,
///      which is a NSLeftMouseDragged when this is invoked from a Compose
///      Move handler — `performWindowDragWithEvent:` documents a mouseDown).
///   2. The helper posts the call via `dispatch_async(dispatch_get_main_queue())`
///      so AppKit's modal event-tracking loop only starts on the next runloop
///      iteration. This gives Compose's child gesture detectors (e.g.
///      reorderable's drag handle) a chance to consume the in-flight gesture
///      before the modal loop steals it.
///
/// On Windows / Linux we keep the synchronous Tao call — those backends
/// don't drive a modal AppKit-style loop and the Compose-side hit-testing is
/// reliable enough.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeDragWindow(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    #[cfg(target_os = "macos")]
    {
        use tao::platform::macos::WindowExtMacOS;
        if let Some(ns_window) = with_window(handle as u64, |window| window.ns_window() as i64) {
            unsafe { crate::platform::macos::ffi::nucleus_tao_start_window_drag(ns_window) };
        }
        return;
    }

    #[cfg(not(target_os = "macos"))]
    {
        with_window(handle as u64, |window| {
            let _ = window.drag_window();
        });
    }
}

/// Begin an interactive resize drag in the given direction. Mirrors the JBR
/// `WLDecoratedPeer.startResize(...)` peer-level hook: the Compose-side
/// `ResizeFrameDecoration` hit-tests the edge band on `onPointerButton` and
/// calls this BEFORE forwarding the event to `scene.sendPointerEvent`, so
/// Compose never sees a click that was claimed by resize.
///
/// Direction encoding (matches Compose-side `ResizeDirection` ordinal):
/// 0=N, 1=S, 2=E, 3=W, 4=NW, 5=NE, 6=SW, 7=SE.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeBeginResizeDrag(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    direction: jint,
) {
    use tao::window::ResizeDirection;
    let dir = match direction {
        0 => ResizeDirection::North,
        1 => ResizeDirection::South,
        2 => ResizeDirection::East,
        3 => ResizeDirection::West,
        4 => ResizeDirection::NorthWest,
        5 => ResizeDirection::NorthEast,
        6 => ResizeDirection::SouthWest,
        7 => ResizeDirection::SouthEast,
        _ => return,
    };
    with_window(handle as u64, |window| {
        let _ = window.drag_resize_window(dir);
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeIsMaximized(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jboolean {
    if with_window(handle as u64, |window| window.is_maximized()).unwrap_or(false) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeIsTiled(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jboolean {
    if with_window(handle as u64, |window| window.is_tiled()).unwrap_or(false) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetMaximized(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    maximized: jboolean,
) {
    send_user_event(UserEvent::SetMaximized {
        handle: handle as u64,
        maximized: maximized != JNI_FALSE,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetMinimized(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    minimized: jboolean,
) {
    send_user_event(UserEvent::SetMinimized {
        handle: handle as u64,
        minimized: minimized != JNI_FALSE,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetAlwaysOnTop(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    always_on_top: jboolean,
) {
    send_user_event(UserEvent::SetAlwaysOnTop {
        handle: handle as u64,
        always_on_top: always_on_top != JNI_FALSE,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetAlwaysOnBottom(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    always_on_bottom: jboolean,
) {
    send_user_event(UserEvent::SetAlwaysOnBottom {
        handle: handle as u64,
        always_on_bottom: always_on_bottom != JNI_FALSE,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetFocusable(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    focusable: jboolean,
) {
    send_user_event(UserEvent::SetFocusable {
        handle: handle as u64,
        focusable: focusable != JNI_FALSE,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetIgnoreCursorEvents(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    ignore: jboolean,
) {
    send_user_event(UserEvent::SetIgnoreCursorEvents {
        handle: handle as u64,
        ignore: ignore != JNI_FALSE,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetVisibleOnAllWorkspaces(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    visible: jboolean,
) {
    send_user_event(UserEvent::SetVisibleOnAllWorkspaces {
        handle: handle as u64,
        visible: visible != JNI_FALSE,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetMinInnerSize(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    width: jdouble,
    height: jdouble,
) {
    send_user_event(UserEvent::SetMinInnerSize {
        handle: handle as u64,
        width,
        height,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetMaxInnerSize(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    width: jdouble,
    height: jdouble,
) {
    send_user_event(UserEvent::SetMaxInnerSize {
        handle: handle as u64,
        width,
        height,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetWindowIcon(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    width: jint,
    height: jint,
    pixels: jni::objects::JByteArray,
) {
    let buf = if pixels.is_null() || width <= 0 || height <= 0 {
        Vec::new()
    } else {
        match env.convert_byte_array(&pixels) {
            Ok(b) => b,
            Err(_) => return,
        }
    };
    send_user_event(UserEvent::SetWindowIcon {
        handle: handle as u64,
        width: width.max(0) as u32,
        height: height.max(0) as u32,
        pixels: buf,
    });
}

/// Windows: sets the big (`ICON_BIG`) window icon, the one the taskbar and
/// Alt+Tab draw, from straight-alpha RGBA. Empty `pixels` clears. No-op
/// elsewhere.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetTaskbarIcon(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    width: jint,
    height: jint,
    pixels: jni::objects::JByteArray,
) {
    #[cfg(target_os = "windows")]
    {
        let buf = if pixels.is_null() || width <= 0 || height <= 0 {
            Vec::new()
        } else {
            match env.convert_byte_array(&pixels) {
                Ok(b) => b,
                Err(_) => return,
            }
        };
        send_user_event(UserEvent::SetTaskbarIcon {
            handle: handle as u64,
            width: width.max(0) as u32,
            height: height.max(0) as u32,
            pixels: buf,
        });
    }
    #[cfg(not(target_os = "windows"))]
    let _ = (env, handle, width, height, pixels);
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetInnerSize(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    width: jdouble,
    height: jdouble,
) {
    send_user_event(UserEvent::SetInnerSize {
        handle: handle as u64,
        width,
        height,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetOuterPosition(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    x: jdouble,
    y: jdouble,
) {
    let handle = handle as u64;
    send_user_event(UserEvent::SetOuterPosition {
        handle,
        x,
        y,
        number: outer_moves::queue(handle),
    });
}

/// Drops the moves still queued for the window: the caller moves it at once.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSupersedeOuterPosition(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    outer_moves::supersede(handle as u64);
}

/// Whether a `nativeSetOuterPosition` has not been applied yet.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeIsOuterPositionQueued(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jboolean {
    if outer_moves::is_queued(handle as u64) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

/// Linux only: see `UserEvent::PopupAnchor`. Logical parent-window pixels.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeLinuxPopupAnchor(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    x: jint,
    y: jint,
    width: jint,
    height: jint,
    shadow_left: jint,
    shadow_top: jint,
    shadow_right: jint,
    shadow_bottom: jint,
) {
    send_user_event(UserEvent::PopupAnchor {
        handle: handle as u64,
        x,
        y,
        width,
        height,
        shadow_left,
        shadow_top,
        shadow_right,
        shadow_bottom,
    });
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeIsFullscreen(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jboolean {
    if with_window(handle as u64, |w| w.fullscreen().is_some()).unwrap_or(false) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetFullscreen(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    fullscreen: jboolean,
) {
    send_user_event(UserEvent::SetFullscreen {
        handle: handle as u64,
        fullscreen: fullscreen != JNI_FALSE,
    });
}

/// Returns the current scale factor of the window (Retina = 2.0, 3.0…).
/// Encoded as `(scale * 1000) as i32` to keep a single JNI signature.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeScaleFactor(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jint {
    with_window(handle as u64, |window| (window.scale_factor() * 1000.0) as jint).unwrap_or(1000)
}

/// Drops the Windows shutdown block reason a session-end query set (#751), once
/// the quit it was waiting for has been cancelled by a window staying open.
/// No-op elsewhere. Event-loop thread only.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeReleaseShutdownBlock(
    _env: JNIEnv,
    _class: JClass,
) {
    #[cfg(target_os = "windows")]
    crate::platform::windows::end_session::release_block();
}

/// The JVM exit has begun (#751): a session end reaching AWT's toolkit thread may
/// now let AWT take its own shutdown path. Called from a shutdown hook. No-op
/// elsewhere.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeMarkJvmExiting(
    _env: JNIEnv,
    _class: JClass,
) {
    #[cfg(target_os = "windows")]
    crate::platform::windows::end_session::mark_jvm_exiting();
}

/// Takes the screen position, in physical pixels, of the last mouse button
/// release, packed as `(x << 32) | (y & 0xffffffff)`; `i64::MIN` when there
/// was none since the last take and on platforms that do not track it (#837).
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeTakeMouseReleaseScreenPosition(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    #[cfg(target_os = "windows")]
    if let Some((x, y)) = tao::platform::windows::take_mouse_release_screen_position() {
        return (i64::from(x) << 32) | i64::from(y as u32);
    }
    jlong::MIN
}
