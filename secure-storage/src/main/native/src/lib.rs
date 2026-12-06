//! JNI bridge behind `dev.nucleusframework.securestorage` on desktop.
//!
//! The credential stores are keyring-rs's (https://github.com/open-source-cooperative/keyring-rs,
//! MIT OR Apache-2.0): `keyring-core`'s `Entry` over the macOS Keychain (legacy file keychain or
//! the Data Protection keychain), the Windows Credential Manager and the freedesktop Secret
//! Service. Inside a Flatpak the Secret Service is out of reach, so the Kotlin side asks the
//! Secret portal for the app's own secret instead ([portal]) and keeps an encrypted store of
//! its own. A packaged Windows app may opt in to a store of its package instead: files in its
//! `LocalState` sealed with DPAPI ([package]).
//!
//! Every call blocks (D-Bus, the Keychain's own prompts): the Kotlin side calls from its own
//! thread, one call at a time. Validation happens on the Kotlin side; this crate only maps.
//!
//! Rules every entry point follows:
//! - it runs under [guarded]: a Rust panic becomes an [Error::Platform] code instead of taking
//!   the whole app down (the release profile unwinds for that reason);
//! - secrets are copied with region copies (`convert_byte_array` / `byte_array_from_slice`, no
//!   pinning) and held in [Zeroizing] buffers, wiped when dropped. This is best effort: copies
//!   inside the OS store and the platform libraries are out of reach;
//! - messages never carry secret bytes, account names or keyring-core's `Debug` output (see
//!   `store::failure`);
//! - nothing is called on the JNI environment once an exception is pending (an allocation that
//!   failed): the code is returned and the JVM throws its own error.

// Each platform reads a different subset of the options and produces a different error set.
#![allow(dead_code)]

mod error;
#[cfg(target_os = "windows")]
mod package;
#[cfg(target_os = "linux")]
mod portal;
mod store;

use std::panic::{catch_unwind, AssertUnwindSafe};

use jni::objects::{JByteArray, JClass, JIntArray, JObject, JObjectArray, JString};
use jni::sys::{jboolean, jint, jlong, JNI_TRUE};
use jni::JNIEnv;
use zeroize::Zeroizing;

pub(crate) use error::{Error, Failure};

/// Returned by [get] and [delete] when no credential matches.
const NOT_FOUND: jint = -1;

/// Checks that the platform's store answers, without touching any credential. Returns `0`, or
/// an [Error] code with a message in `message[0]`.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_securestorage_NativeSecureStorageBridge_nativeProbe<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    flags: jint,
    message: JObjectArray<'local>,
) -> jint {
    guarded(&mut env, &message, |_| store::probe(store::Options::from_flags(flags)).map(|()| 0))
}

/// Creates or replaces the credential of `account` in `service`.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_securestorage_NativeSecureStorageBridge_nativeSet<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    service: JString<'local>,
    account: JString<'local>,
    secret: JByteArray<'local>,
    flags: jint,
    message: JObjectArray<'local>,
) -> jint {
    guarded(&mut env, &message, |env| {
        let (service, account) = strings(env, &service, &account)?;
        let bytes = Zeroizing::new(env.convert_byte_array(&secret).map_err(jni_failure)?);
        let entry = store::entry(&service, &account, store::Options::from_flags(flags))?;
        entry.set_secret(&bytes).map_err(store::failure)?;
        Ok(0)
    })
}

/// Reads the credential of `account` in `service` into `out[0]`. Returns `0`, [NOT_FOUND], or
/// an [Error] code with a message in `message[0]`.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_securestorage_NativeSecureStorageBridge_nativeGet<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    service: JString<'local>,
    account: JString<'local>,
    flags: jint,
    out: JObjectArray<'local>,
    message: JObjectArray<'local>,
) -> jint {
    guarded(&mut env, &message, |env| {
        let (service, account) = strings(env, &service, &account)?;
        let entry = store::entry(&service, &account, store::Options::from_flags(flags))?;
        let secret = match entry.get_secret() {
            Ok(secret) => Zeroizing::new(secret),
            Err(keyring_core::Error::NoEntry) => return Ok(NOT_FOUND),
            Err(error) => return Err(store::failure(error)),
        };
        let array = env.byte_array_from_slice(&secret).map_err(jni_failure)?;
        env.set_object_array_element(&out, 0, array).map_err(jni_failure)?;
        Ok(0)
    })
}

/// Deletes the credential of `account` in `service`. Returns `0`, [NOT_FOUND] when there was
/// none, or an [Error] code with a message in `message[0]`.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_securestorage_NativeSecureStorageBridge_nativeDelete<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    service: JString<'local>,
    account: JString<'local>,
    flags: jint,
    message: JObjectArray<'local>,
) -> jint {
    guarded(&mut env, &message, |env| {
        let (service, account) = strings(env, &service, &account)?;
        let entry = store::entry(&service, &account, store::Options::from_flags(flags))?;
        match entry.delete_credential() {
            Ok(()) => Ok(0),
            Err(keyring_core::Error::NoEntry) => Ok(NOT_FOUND),
            Err(error) => Err(store::failure(error)),
        }
    })
}

/// Deletes every credential of `service` and writes how many into `out[0]`. Returns `0`, or an
/// [Error] code with a message in `message[0]`.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_securestorage_NativeSecureStorageBridge_nativeClear<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    service: JString<'local>,
    flags: jint,
    out: JIntArray<'local>,
    message: JObjectArray<'local>,
) -> jint {
    guarded(&mut env, &message, |env| {
        let service = string(env, &service)?;
        let deleted = store::clear(&service, store::Options::from_flags(flags))?;
        let deleted = jint::try_from(deleted).unwrap_or(jint::MAX);
        env.set_int_array_region(&out, 0, &[deleted]).map_err(jni_failure)?;
        Ok(0)
    })
}

/// Drops the cached store connection (see `store::reset`).
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_securestorage_NativeSecureStorageBridge_nativeReset<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) {
    let _ = catch_unwind(store::reset);
}

/// Asks the Flatpak Secret portal for the app's secret and writes it into `out[0]`, and the
/// `token` to pass next time (if the portal returned one) into `outToken[0]`. Waits at most
/// `timeoutMillis` for the portal's answer. Linux only; [Error::Unsupported] elsewhere.
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_dev_nucleusframework_securestorage_NativeSecureStorageBridge_nativePortalSecret<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    timeout_millis: jlong,
    token: JString<'local>,
    out: JObjectArray<'local>,
    out_token: JObjectArray<'local>,
    message: JObjectArray<'local>,
) -> jint {
    guarded(&mut env, &message, |env| {
        let token = if token.is_null() { None } else { Some(string(env, &token)?) };
        let answer = retrieve_portal_secret(timeout_millis, token)?;
        let secret = Zeroizing::new(answer.secret);
        let array = env.byte_array_from_slice(&secret).map_err(jni_failure)?;
        env.set_object_array_element(&out, 0, array).map_err(jni_failure)?;
        if let Some(next) = answer.token.as_deref() {
            let text = env.new_string(next).map_err(jni_failure)?;
            env.set_object_array_element(&out_token, 0, JObject::from(text)).map_err(jni_failure)?;
        }
        Ok(0)
    })
}

#[cfg(target_os = "linux")]
fn retrieve_portal_secret(timeout_millis: jlong, token: Option<String>) -> Result<portal::PortalSecret, Failure> {
    portal::retrieve_secret(std::time::Duration::from_millis(timeout_millis.max(0) as u64), token)
}

#[cfg(not(target_os = "linux"))]
fn retrieve_portal_secret(_timeout_millis: jlong, _token: Option<String>) -> Result<PortalSecret, Failure> {
    Err(Failure::new(Error::Unsupported, "the Secret portal only exists on Linux"))
}

/// The portal's answer type on the platforms without a portal, so the bridge compiles there.
#[cfg(not(target_os = "linux"))]
pub(crate) struct PortalSecret {
    pub(crate) secret: Vec<u8>,
    pub(crate) token: Option<String>,
}

/// Writes the package family name of the running process into `out[0]`. Returns `0`, or
/// [Error::AccessDenied] when the process has no package identity. Windows only;
/// [Error::Unsupported] elsewhere.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_securestorage_NativeSecureStorageBridge_nativePackageFamilyName<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    out: JObjectArray<'local>,
    message: JObjectArray<'local>,
) -> jint {
    guarded(&mut env, &message, |env| {
        let name = package_family_name()?;
        let text = env.new_string(name).map_err(jni_failure)?;
        env.set_object_array_element(&out, 0, JObject::from(text)).map_err(jni_failure)?;
        Ok(0)
    })
}

/// Seals (`seal` true) or opens `data` with the user's DPAPI key bound to `entropy`, into
/// `out[0]`. Windows only; [Error::Unsupported] elsewhere.
#[no_mangle]
pub extern "system" fn Java_dev_nucleusframework_securestorage_NativeSecureStorageBridge_nativeDpapi<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    seal: jboolean,
    data: JByteArray<'local>,
    entropy: JByteArray<'local>,
    out: JObjectArray<'local>,
    message: JObjectArray<'local>,
) -> jint {
    guarded(&mut env, &message, |env| {
        let data = Zeroizing::new(env.convert_byte_array(&data).map_err(jni_failure)?);
        let entropy = env.convert_byte_array(&entropy).map_err(jni_failure)?;
        let result = dpapi(seal == JNI_TRUE, &data, &entropy)?;
        let array = env.byte_array_from_slice(&result).map_err(jni_failure)?;
        env.set_object_array_element(&out, 0, array).map_err(jni_failure)?;
        Ok(0)
    })
}

#[cfg(target_os = "windows")]
fn package_family_name() -> Result<String, Failure> {
    package::family_name()
}

#[cfg(target_os = "windows")]
fn dpapi(seal: bool, data: &[u8], entropy: &[u8]) -> Result<Zeroizing<Vec<u8>>, Failure> {
    if seal {
        package::protect(data, entropy)
    } else {
        package::unprotect(data, entropy)
    }
}

#[cfg(not(target_os = "windows"))]
fn package_family_name() -> Result<String, Failure> {
    Err(Failure::new(Error::Unsupported, "package identity only exists on Windows"))
}

#[cfg(not(target_os = "windows"))]
fn dpapi(_seal: bool, _data: &[u8], _entropy: &[u8]) -> Result<Zeroizing<Vec<u8>>, Failure> {
    Err(Failure::new(Error::Unsupported, "DPAPI only exists on Windows"))
}

/// Runs an entry point's body: its code on success, its [Failure] reported through `message`,
/// a panic turned into [Error::Platform].
fn guarded<'local>(
    env: &mut JNIEnv<'local>,
    message: &JObjectArray<'local>,
    body: impl FnOnce(&mut JNIEnv<'local>) -> Result<jint, Failure>,
) -> jint {
    let outcome = catch_unwind(AssertUnwindSafe(|| body(env)));
    match outcome {
        Ok(Ok(code)) => code,
        Ok(Err(failure)) => report(env, message, failure),
        Err(_) => report(env, message, Failure::new(Error::Platform, "the native secure storage code panicked")),
    }
}

fn strings(env: &mut JNIEnv, service: &JString, account: &JString) -> Result<(String, String), Failure> {
    Ok((string(env, service)?, string(env, account)?))
}

fn string(env: &mut JNIEnv, value: &JString) -> Result<String, Failure> {
    if value.is_null() {
        return Err(Failure::new(Error::InvalidArgument, "null string"));
    }
    env.get_string(value).map(Into::into).map_err(jni_failure)
}

fn jni_failure(error: jni::errors::Error) -> Failure {
    Failure::new(Error::Platform, format!("JNI: {error}"))
}

fn report(env: &mut JNIEnv, message: &JObjectArray, failure: Failure) -> jint {
    // A pending exception (an allocation that failed) forbids further JNI calls: the JVM throws
    // it as soon as we return.
    if !env.exception_check().unwrap_or(true) {
        if let Ok(text) = env.new_string(&failure.message) {
            let _ = env.set_object_array_element(message, 0, JObject::from(text));
        }
    }
    failure.kind.code()
}
