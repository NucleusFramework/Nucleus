//! The Windows package store's native half: the app's package identity and DPAPI.
//!
//! The Kotlin side (`WindowsPackageSecretBackend`) keeps each secret as a file in the package's
//! `LocalState`, sealed here with `CryptProtectData` (user scope, no UI) and its name as the
//! optional entropy, so a file moved to another name does not open.

use std::ptr;

use windows_sys::Win32::Foundation::{
    LocalFree, APPMODEL_ERROR_NO_PACKAGE, ERROR_INSUFFICIENT_BUFFER, ERROR_INVALID_DATA, ERROR_SUCCESS, HLOCAL,
};
use windows_sys::Win32::Security::Cryptography::{
    CryptProtectData, CryptUnprotectData, CRYPTPROTECT_UI_FORBIDDEN, CRYPT_INTEGER_BLOB,
};
use windows_sys::Win32::Storage::Packaging::Appx::GetCurrentPackageFamilyName;
use zeroize::Zeroizing;

use crate::{Error, Failure};

/// The package family name of the running process, or [Error::AccessDenied] when it has no
/// package identity (not installed from an MSIX / AppX package).
pub(crate) fn family_name() -> Result<String, Failure> {
    let mut length: u32 = 0;
    // SAFETY: a null buffer with a zero length asks for the length.
    let status = unsafe { GetCurrentPackageFamilyName(&mut length, ptr::null_mut()) };
    match status {
        APPMODEL_ERROR_NO_PACKAGE => return Err(no_identity()),
        ERROR_INSUFFICIENT_BUFFER => {}
        other => return Err(win32("GetCurrentPackageFamilyName", other)),
    }
    let mut buffer = vec![0u16; length as usize];
    // SAFETY: the buffer holds `length` UTF-16 units, the length the call asked for.
    let status = unsafe { GetCurrentPackageFamilyName(&mut length, buffer.as_mut_ptr()) };
    match status {
        ERROR_SUCCESS => {}
        APPMODEL_ERROR_NO_PACKAGE => return Err(no_identity()),
        other => return Err(win32("GetCurrentPackageFamilyName", other)),
    }
    // `length` counts the terminating NUL.
    let end = buffer.iter().position(|&unit| unit == 0).unwrap_or(buffer.len());
    String::from_utf16(&buffer[..end]).map_err(|_| Failure::new(Error::Platform, "package family name is not UTF-16"))
}

/// Seals `data` with the user's DPAPI key, bound to `entropy`.
pub(crate) fn protect(data: &[u8], entropy: &[u8]) -> Result<Zeroizing<Vec<u8>>, Failure> {
    crypt(data, entropy, true)
}

/// Opens what [protect] sealed with the same `entropy`. Altered data, another entropy or another
/// user's blob is [Error::Corrupted].
pub(crate) fn unprotect(data: &[u8], entropy: &[u8]) -> Result<Zeroizing<Vec<u8>>, Failure> {
    crypt(data, entropy, false)
}

fn crypt(data: &[u8], entropy: &[u8], seal: bool) -> Result<Zeroizing<Vec<u8>>, Failure> {
    let length = |len: usize| u32::try_from(len).map_err(|_| Failure::new(Error::TooLarge, "data exceeds 4 GB"));
    let input = CRYPT_INTEGER_BLOB { cbData: length(data.len())?, pbData: data.as_ptr() as *mut u8 };
    let extra = CRYPT_INTEGER_BLOB { cbData: length(entropy.len())?, pbData: entropy.as_ptr() as *mut u8 };
    let mut output = CRYPT_INTEGER_BLOB { cbData: 0, pbData: ptr::null_mut() };
    // SAFETY: the input blobs point at live slices that DPAPI only reads; the output blob is
    // allocated by DPAPI with LocalAlloc and freed below.
    let ok = unsafe {
        if seal {
            CryptProtectData(
                &input,
                ptr::null(),
                &extra,
                ptr::null(),
                ptr::null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            )
        } else {
            CryptUnprotectData(
                &input,
                ptr::null_mut(),
                &extra,
                ptr::null(),
                ptr::null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            )
        }
    };
    if ok == 0 {
        // SAFETY: no precondition.
        let code = unsafe { windows_sys::Win32::Foundation::GetLastError() };
        return Err(if !seal && code == ERROR_INVALID_DATA {
            Failure::new(Error::Corrupted, "the secret file does not open: altered, moved or not this user's")
        } else {
            win32(if seal { "CryptProtectData" } else { "CryptUnprotectData" }, code)
        });
    }
    // SAFETY: on success DPAPI hands out `cbData` bytes at `pbData`.
    let bytes = unsafe { std::slice::from_raw_parts(output.pbData, output.cbData as usize) };
    let result = Zeroizing::new(bytes.to_vec());
    // SAFETY: the plaintext is wiped before its LocalAlloc buffer goes back.
    unsafe {
        ptr::write_bytes(output.pbData, 0, output.cbData as usize);
        LocalFree(output.pbData as HLOCAL);
    }
    Ok(result)
}

fn no_identity() -> Failure {
    Failure::new(
        Error::AccessDenied,
        "the app has no package identity: the Windows package store needs an MSIX / AppX install",
    )
}

fn win32(call: &str, code: u32) -> Failure {
    Failure::new(Error::Platform, format!("{call} failed (Win32 error {code})"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip_bound_to_its_entropy() {
        let sealed = protect(b"secret", b"svc\0acct").unwrap();
        assert_eq!(&unprotect(&sealed, b"svc\0acct").unwrap()[..], b"secret");
        assert_eq!(unprotect(&sealed, b"svc\0other").unwrap_err().kind, Error::Corrupted);
        let mut altered = sealed.to_vec();
        let last = altered.len() - 1;
        altered[last] ^= 1;
        assert_eq!(unprotect(&altered, b"svc\0acct").unwrap_err().kind, Error::Corrupted);
    }

    #[test]
    fn an_unpackaged_process_has_no_identity() {
        assert_eq!(family_name().unwrap_err().kind, Error::AccessDenied);
    }
}
