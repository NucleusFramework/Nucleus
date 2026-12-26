//! JNI bridge behind `dev.nucleusframework.print` on desktop.
//!
//! Two ways to print, as platforms want it. macOS shows a preview in its dialog, so it takes the
//! finished PDF ([`platform::print_pdf`]). Linux and Windows show a dialog first
//! ([`platform::show_dialog`]): its answer tells Kotlin the paper and the pages to write, and the
//! file comes back to the same [`platform::Job`].

// Each platform prints one of the two ways.
#![allow(dead_code)]

mod error;

#[cfg(target_os = "linux")]
#[path = "linux.rs"]
mod platform;
#[cfg(target_os = "macos")]
#[path = "macos.rs"]
mod platform;
#[cfg(target_os = "windows")]
#[path = "windows.rs"]
mod platform;

use jni::objects::{JClass, JDoubleArray, JObjectArray, JString};
use jni::sys::{jboolean, jint, jlong};
use jni::JNIEnv;

pub(crate) use error::{Error, Result};

/// The window a dialog belongs to.
#[derive(Clone, Debug, Default)]
pub(crate) struct Parent {
    /// `HWND` on Windows, `NSWindow*` on macOS, 0 for the app's frontmost window.
    pub(crate) handle: i64,
    /// XDG portal `parent_window` (`x11:<hex>` / `wayland:<token>`) or empty.
    pub(crate) portal: String,
}

/// What the user chose, as far as the document has to follow it. The rest (copies, sides,
/// quality…) stays with the job.
#[derive(Clone, Debug, PartialEq)]
pub(crate) struct Sheet {
    /// In points, turned as the paper is.
    pub(crate) width: f64,
    pub(crate) height: f64,
    /// 1 for the size it has.
    pub(crate) scale: f64,
    pub(crate) reversed: bool,
    pub(crate) parity: Parity,
    /// Pages from 0, both ends included; empty for all.
    pub(crate) ranges: Vec<(u32, u32)>,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub(crate) enum Parity {
    All = 0,
    Odd = 1,
    Even = 2,
}

/// Shows the dialog and waits for its answer. Gives a job to hand to `nativeSend` or
/// `nativeDiscard`, `0` when the user gave up, or an [`Error`] code, negative, with its message
/// in `message[0]`.
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_dev_nucleusframework_print_NativePrintBridge_nativeShowDialog<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    title: JString<'local>,
    parent_handle: jlong,
    parent_portal: JString<'local>,
    sheet: JDoubleArray<'local>,
    ranges: JObjectArray<'local>,
    message: JObjectArray<'local>,
) -> jlong {
    let shown = parent(&mut env, parent_handle, &parent_portal)
        .and_then(|parent| platform::show_dialog(&string(&mut env, &title)?, &parent));
    let answered = match shown {
        Ok(Some((job, chosen))) => write_sheet(&mut env, &chosen, &sheet, &ranges).map(|()| Some(job)),
        Ok(None) => Ok(None),
        Err(error) => Err(error),
    };
    match answered {
        Ok(Some(job)) => Box::into_raw(Box::new(job)) as jlong,
        Ok(None) => 0,
        Err(error) => -jlong::from(report(&mut env, &message, error)),
    }
}

/// Prints the file at `path` as the dialog of `job` said, and forgets the job. `0` or an
/// [`Error`] code.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_print_NativePrintBridge_nativeSend<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    job: jlong,
    path: JString<'local>,
    message: JObjectArray<'local>,
) -> jint {
    // SAFETY: made by nativeShowDialog, and given once to one of the two functions that take it.
    let job = unsafe { Box::from_raw(job as *mut platform::Job) };
    let sent = string(&mut env, &path).and_then(|path| platform::send(*job, path.as_ref()));
    match sent {
        Ok(()) => 0,
        Err(error) => report(&mut env, &message, error),
    }
}

/// Forgets a job that will not be printed.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_print_NativePrintBridge_nativeDiscard(
    _env: JNIEnv,
    _class: JClass,
    job: jlong,
) {
    // SAFETY: as in nativeSend.
    drop(unsafe { Box::from_raw(job as *mut platform::Job) });
}

/// Shows the dialog for the PDF at `path` and prints it. `0` when it is printed, `-1` when the
/// user gave up, or an [`Error`] code.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_print_NativePrintBridge_nativePrintPdf<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    title: JString<'local>,
    path: JString<'local>,
    window: jlong,
    scaling: jint,
    message: JObjectArray<'local>,
) -> jint {
    let printed = string(&mut env, &title)
        .and_then(|title| Ok((title, string(&mut env, &path)?)))
        .and_then(|(title, path)| platform::print_pdf(title, path, window, scaling));
    match printed {
        Ok(true) => 0,
        Ok(false) => -1,
        Err(error) => report(&mut env, &message, error),
    }
}

/// Whether this desktop can show a print dialog.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_print_NativePrintBridge_nativeIsAvailable(
    _env: JNIEnv,
    _class: JClass,
) -> jboolean {
    platform::is_available().into()
}

fn write_sheet(env: &mut JNIEnv, chosen: &Sheet, sheet: &JDoubleArray, ranges: &JObjectArray) -> Result<()> {
    let values = [
        chosen.width,
        chosen.height,
        chosen.scale,
        f64::from(u8::from(chosen.reversed)),
        f64::from(chosen.parity as u8),
    ];
    env.set_double_array_region(sheet, 0, &values).map_err(jni_error)?;
    let text = chosen.ranges.iter().map(|(from, to)| format!("{from}-{to}")).collect::<Vec<_>>().join(",");
    let text = env.new_string(text).map_err(jni_error)?;
    env.set_object_array_element(ranges, 0, text).map_err(jni_error)
}

fn report(env: &mut JNIEnv, message: &JObjectArray, error: Error) -> jint {
    if let Ok(text) = env.new_string(error.to_string()) {
        let _ = env.set_object_array_element(message, 0, text);
    }
    error.code()
}

fn parent(env: &mut JNIEnv, handle: jlong, portal: &JString) -> Result<Parent> {
    let portal = if portal.is_null() { String::new() } else { string(env, portal)? };
    Ok(Parent { handle, portal })
}

fn string(env: &mut JNIEnv, value: &JString) -> Result<String> {
    env.get_string(value).map(String::from).map_err(jni_error)
}

fn jni_error(error: jni::errors::Error) -> Error {
    Error::Platform(format!("JNI: {error}"))
}
