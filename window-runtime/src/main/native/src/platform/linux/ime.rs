// Caret-rect plumbing for the Linux IME (#558).
//
// The three backends split by how the platform asks for the caret. macOS is
// pull-based, so `platform/macos/ime.rs` swizzles
// `firstRectForCharacterRange:` because AppKit asks the view where the caret
// is. Windows and Linux are push-based — the app tells the input context — and
// tao already owns that call.
//
// Where Linux differs from Windows is the shape of the answer. IMM32 takes a
// *point* and hangs the candidate list off it, so `platform/windows/ime.rs`
// sends the caret's bottom edge and is done. GTK takes the *area* the cursor
// covers and the input method keeps its own windows off that area, so the full
// rect goes through: pass a bare point and the "Tab to select" hint sits on top
// of the composition it is describing. Hence `set_ime_cursor_area` rather than
// `set_ime_position` here, and no bottom-edge adjustment — GTK derives the
// placement from the rect itself.

use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jlong};
use jni::JNIEnv;

use tao::dpi::{PhysicalPosition, PhysicalSize};
use tao::platform::unix::WindowExtUnix;

use crate::state::WINDOWS;

/// Reports the caret rectangle to the input method, in *window-local physical
/// pixels* with a top-left origin — the same contract as the macOS and Windows
/// implementations, which is why the JVM side passes the same four numbers to
/// all three.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetImeRect(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    x_px: jint,
    y_px: jint,
    w_px: jint,
    h_px: jint,
) {
    let guard = match WINDOWS.lock() {
        Ok(g) => g,
        Err(_) => return,
    };
    let Some(map) = guard.as_ref() else { return };
    if let Some(window) = map.get(&(handle as u64)) {
        window.set_ime_cursor_area(
            PhysicalPosition::new(x_px, y_px),
            PhysicalSize::new(w_px.max(0), h_px.max(0)),
        );
    }
}

/// Tells the window whether a text field owns the input (#842). The GTK input
/// context is focused only while one does: on Wayland, focusing it sends
/// text-input `enable`, which compositors answer with the on-screen keyboard.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetImeAllowed(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    allowed: jboolean,
) {
    let guard = match WINDOWS.lock() {
        Ok(g) => g,
        Err(_) => return,
    };
    let Some(map) = guard.as_ref() else { return };
    if let Some(window) = map.get(&(handle as u64)) {
        window.set_ime_allowed(allowed != 0);
    }
}

/// The focused field's text around the caret, for the input method (#1133). Same
/// contract as on macOS: [text] is a window of the field starting at [offset],
/// and the selection is document-absolute, all in UTF-16 units. GTK takes a
/// cursor and no anchor, so only [sel_end] counts.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeSetImeDocument(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    text: JString,
    offset: jlong,
    _sel_start: jlong,
    sel_end: jlong,
) {
    // Raw UTF-16, not `get_string`: a lossy decode would shift the offsets.
    let raw_env = env.get_raw();
    if raw_env.is_null() || text.as_raw().is_null() {
        return;
    }
    let utf16: Vec<u16> = unsafe {
        let (Some(get_length), Some(get_region)) =
            ((**raw_env).GetStringLength, (**raw_env).GetStringRegion)
        else {
            return;
        };
        let len = get_length(raw_env, text.as_raw()).max(0);
        let mut buf = vec![0u16; len as usize];
        get_region(raw_env, text.as_raw(), 0, len, buf.as_mut_ptr());
        buf
    };
    let cursor = sel_end.saturating_sub(offset).max(0) as usize;
    let guard = match WINDOWS.lock() {
        Ok(g) => g,
        Err(_) => return,
    };
    let Some(map) = guard.as_ref() else { return };
    if let Some(window) = map.get(&(handle as u64)) {
        window.set_ime_surrounding_text(&utf16, cursor);
    }
}

/// Asks the compositor for its on-screen keyboard (#1133).
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoBridge_nativeShowOnScreenKeyboard(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    let guard = match WINDOWS.lock() {
        Ok(g) => g,
        Err(_) => return,
    };
    let Some(map) = guard.as_ref() else { return };
    if let Some(window) = map.get(&(handle as u64)) {
        window.show_on_screen_keyboard();
    }
}
