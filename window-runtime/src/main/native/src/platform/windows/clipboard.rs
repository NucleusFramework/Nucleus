// Native Windows clipboard for Compose (no AWT toolkit on copy / paste).
//
// A thin, format-agnostic layer over `clipboard-win`: open the clipboard for
// the Tao window, list what it holds, read one format as raw bytes, publish a
// set of formats in one `EmptyClipboard` transaction. Every codec (UTF-16
// text, CF_HTML, RTF, PNG, CF_DIBV5) lives in Kotlin
// (`TaoWindowsClipboardFormats.kt`), where it is unit-tested; only CF_HDROP is
// typed here, because `DragQueryFileW` already handles both the wide and the
// ANSI `DROPFILES` layouts.
//
// Every entry point runs its body under `catch_unwind` and maps a failure to
// the "nothing" value of its return type, which the Kotlin side treats as an
// unavailable clipboard. Note that the release profile is `panic = "abort"`, so
// the guard only helps in dev builds: the bodies themselves avoid every
// panicking path (no indexing, no unwrap).
//
// Threading: any thread. `OpenClipboard` / `CloseClipboard` must pair on one
// thread, which every call here does before returning.

use std::ffi::c_void;
use std::panic::{catch_unwind, AssertUnwindSafe};

use clipboard_win::{formats, raw, Clipboard, Getter};
use jni::objects::{JByteArray, JClass, JIntArray, JObjectArray, JString};
use jni::sys::{jboolean, jbyteArray, jint, jintArray, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

/// `OpenClipboard` fails while another process holds the clipboard open. Ten
/// attempts 5 ms apart (Chromium's value) bound the wait to ~50 ms.
const OPEN_ATTEMPTS: usize = 10;

/// Separates paths in the CF_HDROP string crossing JNI. NUL cannot occur in a
/// Windows path, and JNI's modified UTF-8 carries it fine.
const PATH_SEPARATOR: char = '\0';

fn guard<T>(fallback: T, body: impl FnOnce() -> T) -> T {
    catch_unwind(AssertUnwindSafe(body)).unwrap_or(fallback)
}

fn open(owner: jlong) -> Option<Clipboard> {
    Clipboard::new_attempts_for(owner as isize as *mut c_void, OPEN_ATTEMPTS).ok()
}

/// `GetClipboardSequenceNumber`: changes on every clipboard write, by any
/// process. 0 when the window station denies access.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoWindowsClipboardBridge_nativeSequenceNumber(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    guard(0, || raw::seq_num().map_or(0, |n| n.get() as jint))
}

/// `RegisterClipboardFormatW(name)`: the id of a named format ("HTML Format",
/// "Rich Text Format", "PNG"), stable for the session. 0 on failure.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoWindowsClipboardBridge_nativeRegisterFormat(
    mut env: JNIEnv,
    _class: JClass,
    name: JString,
) -> jint {
    let Ok(name) = env.get_string(&name).map(String::from) else {
        return 0;
    };
    guard(0, || raw::register_format(&name).map_or(0, |id| id.get() as jint))
}

/// Every format the clipboard offers, in the order the owner placed them, then
/// the ones Windows synthesizes. Null when the clipboard cannot be opened.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoWindowsClipboardBridge_nativeAvailableFormats(
    env: JNIEnv,
    _class: JClass,
    owner: jlong,
) -> jintArray {
    let formats = guard(None, || {
        let _clipboard = open(owner)?;
        Some(raw::EnumFormats::new().map(|f| f as jint).collect::<Vec<jint>>())
    });
    let Some(formats) = formats else {
        return std::ptr::null_mut();
    };
    let Ok(array) = env.new_int_array(formats.len() as jint) else {
        return std::ptr::null_mut();
    };
    if env.set_int_array_region(&array, 0, &formats).is_err() {
        return std::ptr::null_mut();
    }
    array.into_raw()
}

/// The raw bytes of [format] (`GlobalSize` bytes, so possibly padded past the
/// payload). Null when the format is absent or the clipboard cannot be opened.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoWindowsClipboardBridge_nativeReadRaw(
    env: JNIEnv,
    _class: JClass,
    owner: jlong,
    format: jint,
) -> jbyteArray {
    let bytes = guard(None, || {
        let _clipboard = open(owner)?;
        let mut out = Vec::new();
        formats::RawData(format as u32).read_clipboard(&mut out).ok()?;
        Some(out)
    });
    match bytes {
        Some(bytes) => env
            .byte_array_from_slice(&bytes)
            .map(JByteArray::into_raw)
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

/// CF_HDROP as NUL-separated absolute paths. Null when absent.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoWindowsClipboardBridge_nativeReadFileList(
    env: JNIEnv,
    _class: JClass,
    owner: jlong,
) -> jstring {
    let paths = guard(None, || {
        let _clipboard = open(owner)?;
        let mut out: Vec<String> = Vec::new();
        formats::FileList.read_clipboard(&mut out).ok()?;
        Some(out.join(&PATH_SEPARATOR.to_string()))
    });
    match paths {
        Some(paths) => env
            .new_string(paths)
            .map(JString::into_raw)
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

/// Empties the clipboard (making [owner] its owner) and publishes CF_HDROP from
/// the NUL-separated [files] when non-null, then each `formats[i]` with
/// `data[i]`, in that order (the order readers see). True only when every
/// format was set.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoWindowsClipboardBridge_nativeWrite(
    mut env: JNIEnv,
    _class: JClass,
    owner: jlong,
    formats: JIntArray,
    data: JObjectArray,
    files: JString,
) -> jboolean {
    let Some(payload) = collect_payload(&mut env, &formats, &data) else {
        return JNI_FALSE;
    };
    let files: Option<Vec<String>> = if files.is_null() {
        None
    } else {
        match env.get_string(&files) {
            Ok(files) => Some(
                String::from(files)
                    .split(PATH_SEPARATOR)
                    .filter(|p| !p.is_empty())
                    .map(str::to_owned)
                    .collect(),
            ),
            Err(_) => return JNI_FALSE,
        }
    };
    let written = guard(false, || {
        let Some(_clipboard) = open(owner) else {
            return false;
        };
        if raw::empty().is_err() {
            return false;
        }
        let mut complete = true;
        if let Some(files) = files.as_deref().filter(|f| !f.is_empty()) {
            complete &= raw::set_file_list_with(files, clipboard_win::options::NoClear).is_ok();
        }
        for (format, bytes) in &payload {
            complete &= raw::set_without_clear(*format, bytes).is_ok();
        }
        complete
    });
    if written {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

fn collect_payload(env: &mut JNIEnv, formats: &JIntArray, data: &JObjectArray) -> Option<Vec<(u32, Vec<u8>)>> {
    let count = env.get_array_length(formats).ok()?;
    if env.get_array_length(data).ok()? != count {
        return None;
    }
    let mut ids = vec![0 as jint; count as usize];
    env.get_int_array_region(formats, 0, &mut ids).ok()?;
    let mut payload = Vec::with_capacity(ids.len());
    for (index, id) in ids.into_iter().enumerate() {
        let element = env.get_object_array_element(data, index as jint).ok()?;
        let bytes = env.convert_byte_array(JByteArray::from(element)).ok()?;
        payload.push((id as u32, bytes));
    }
    Some(payload)
}

/// Empties the clipboard. False when it cannot be opened.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_window_tao_ffi_NativeTaoWindowsClipboardBridge_nativeClear(
    _env: JNIEnv,
    _class: JClass,
    owner: jlong,
) -> jboolean {
    let cleared = guard(false, || open(owner).is_some_and(|_clipboard| raw::empty().is_ok()));
    if cleared {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}
