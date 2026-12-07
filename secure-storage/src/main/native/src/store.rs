//! The keyring-rs store of each OS, and the mapping of keyring-core errors.

use std::collections::HashMap;
use std::sync::Arc;

use keyring_core::{CredentialStore, Entry};

use crate::{Error, Failure};

/// Per-call options, packed by `NativeSecureStorageBridge.flags`.
#[derive(Clone, Copy, Debug, Default)]
pub(crate) struct Options {
    /// macOS: the Data Protection keychain instead of the legacy file keychain.
    pub(crate) data_protection: bool,
    /// The Data Protection keychain's `access-policy`, `None` for its default (when unlocked).
    pub(crate) access_policy: Option<&'static str>,
}

/// `SecretAccessibility`, by ordinal.
const ACCESS_POLICIES: [&str; 4] = [
    "after-first-unlock",
    "after-first-unlock-this-device-only",
    "when-unlocked",
    "when-unlocked-this-device-only",
];

impl Options {
    /// Bit 0: data protection. Bits 8..15: `SecretAccessibility` ordinal + 1, `0` for the default.
    pub(crate) fn from_flags(flags: i32) -> Self {
        let accessibility = ((flags >> 8) & 0xff) as usize;
        Options {
            data_protection: flags & 1 != 0,
            access_policy: accessibility.checked_sub(1).and_then(|i| ACCESS_POLICIES.get(i).copied()),
        }
    }
}

/// The entry of `account` in `service`. Nothing is read or written yet.
pub(crate) fn entry(service: &str, account: &str, options: Options) -> Result<Entry, Failure> {
    platform::entry(service, account, options)
}

/// Whether the store answers.
pub(crate) fn probe(options: Options) -> Result<(), Failure> {
    platform::probe(options)
}

/// Drops the cached connection, so the next call opens a new one. Called by the Kotlin side
/// after it gave up on a call that never returned (a prompt nobody completes): the stuck call
/// keeps its own connection, the next ones must not queue behind it.
pub(crate) fn reset() {
    platform::forget_on(Error::Unavailable);
}

fn build(
    store: &Arc<CredentialStore>,
    service: &str,
    account: &str,
    modifiers: &HashMap<&str, &str>,
) -> Result<Entry, Failure> {
    Entry::new_in_store_with_modifiers(store, service, account, modifiers).map_err(failure)
}

/// Deletes every credential of `service` (in every collection on Linux), returning how many.
pub(crate) fn clear(service: &str, options: Options) -> Result<usize, Failure> {
    let entries = platform::search_service(service, options)?;
    let mut deleted = 0;
    for entry in entries {
        match entry.delete_credential() {
            Ok(()) => deleted += 1,
            // Deleted by someone else in between.
            Err(keyring_core::Error::NoEntry) => {}
            Err(error) => return Err(failure(error)),
        }
    }
    Ok(deleted)
}

/// Maps a keyring-core error. [keyring_core::Error::NoEntry] is handled by the callers.
///
/// The message is built here, never from keyring-core's `Display` / `Debug`: `Ambiguous` prints
/// its entries (service and account, often an e-mail address), `BadEncoding` / `BadDataFormat`
/// carry the bytes read back (the secret itself) and print the platform error with `{:?}`. Only
/// the platform's own error text is kept, for `PlatformFailure` / `NoStorageAccess`: an OSStatus,
/// a Win32 or D-Bus error, none of which holds the secret.
pub(crate) fn failure(error: keyring_core::Error) -> Failure {
    use keyring_core::Error as K;
    let (kind, message) = match &error {
        K::PlatformFailure(inner) => (
            platform::classify(inner.as_ref()).unwrap_or(Error::Platform),
            format!("Platform failure: {inner}"),
        ),
        K::NoStorageAccess(inner) => (
            platform::classify(inner.as_ref()).unwrap_or(Error::Unavailable),
            format!("The credential store cannot be accessed: {inner}"),
        ),
        K::NoEntry => (Error::Platform, "No such credential".to_string()),
        K::BadEncoding(_) | K::BadDataFormat(..) => (Error::Corrupted, "The stored secret is malformed".to_string()),
        K::BadStoreFormat(_) => (Error::Corrupted, "The credential store's data is malformed".to_string()),
        K::TooLong(name, limit) if name.contains("secret") || name.contains("password") => {
            (Error::TooLarge, format!("The secret is longer than the store's limit of {limit} bytes"))
        }
        K::TooLong(_, limit) => (
            Error::InvalidArgument,
            format!("The service or account name is longer than the store's limit of {limit}"),
        ),
        K::Invalid(_, _) => (
            Error::InvalidArgument,
            "The store refused the service or account name".to_string(),
        ),
        K::Ambiguous(items) => (
            Error::Ambiguous,
            format!("{} credentials match this service and account", items.len()),
        ),
        K::NoDefaultStore | K::NotSupportedByStore(_) => {
            (Error::Unsupported, "The credential store does not support this".to_string())
        }
        _ => (Error::Platform, "Unknown credential store error".to_string()),
    };
    platform::forget_on(kind);
    Failure::new(kind, message)
}

#[cfg(target_os = "macos")]
mod platform {
    use super::*;
    use apple_native_keyring_store::{keychain, protected};
    use std::sync::OnceLock;

    static KEYCHAIN: OnceLock<Arc<CredentialStore>> = OnceLock::new();
    static PROTECTED: OnceLock<Arc<CredentialStore>> = OnceLock::new();

    fn store(options: Options) -> Result<Arc<CredentialStore>, Failure> {
        let cell = if options.data_protection { &PROTECTED } else { &KEYCHAIN };
        if let Some(store) = cell.get() {
            return Ok(store.clone());
        }
        let store: Arc<CredentialStore> = if options.data_protection {
            protected::Store::new().map_err(failure)?
        } else {
            keychain::Store::new().map_err(failure)?
        };
        Ok(cell.get_or_init(|| store).clone())
    }

    pub(super) fn entry(service: &str, account: &str, options: Options) -> Result<Entry, Failure> {
        let store = store(options)?;
        let mut modifiers = HashMap::new();
        if options.data_protection {
            if let Some(policy) = options.access_policy {
                modifiers.insert("access-policy", policy);
            }
        }
        build(&store, service, account, &modifiers)
    }

    /// Deletes an item nobody writes: creating the store touches no keychain, and without a
    /// `keychain-access-groups` entitlement the Data Protection keychain still answers lookups
    /// (not found) while refusing every add or delete with -34018. A delete of a missing item
    /// shows that refusal and writes nothing.
    pub(super) fn probe(options: Options) -> Result<(), Failure> {
        match entry(PROBE_SERVICE, PROBE_ACCOUNT, options)?.delete_credential() {
            Ok(_) | Err(keyring_core::Error::NoEntry) => Ok(()),
            Err(error) => Err(failure(error)),
        }
    }

    const PROBE_SERVICE: &str = "dev.nucleusframework.securestorage.probe";
    const PROBE_ACCOUNT: &str = "probe";

    /// Generic passwords whose `kSecAttrService` is [service]. Items that would show an
    /// authentication dialog are skipped by the Data Protection store's search.
    pub(super) fn search_service(service: &str, options: Options) -> Result<Vec<Entry>, Failure> {
        let spec = HashMap::from([("service", service)]);
        store(options)?.search(&spec).map_err(failure)
    }

    /// The OSStatus codes keyring-core folds into PlatformFailure / NoStorageAccess.
    pub(super) fn classify(error: &(dyn std::error::Error + 'static)) -> Option<Error> {
        let status = error.downcast_ref::<security_framework::base::Error>()?.code();
        match status {
            -128 => Some(Error::UserCanceled),        // errSecUserCanceled
            -25293 => Some(Error::AccessDenied),      // errSecAuthFailed
            -34018 => Some(Error::AccessDenied),      // errSecMissingEntitlement
            -25308 => Some(Error::Unavailable),       // errSecInteractionNotAllowed
            -25291 | -25292 => Some(Error::Unavailable), // errSecNotAvailable, errSecReadOnly
            _ => None,
        }
    }

    pub(super) fn forget_on(_kind: Error) {}
}

#[cfg(target_os = "windows")]
mod platform {
    use super::*;
    use std::sync::OnceLock;

    static STORE: OnceLock<Arc<CredentialStore>> = OnceLock::new();

    /// Target names are `<account>@<service>`, and a service may not contain `@`: the store's
    /// default (`<account>.<service>`) makes account `a.b` of service `c` and account `a` of
    /// service `b.c` the same credential (zalando/go-keyring#102), and `clear` could not tell
    /// services apart. Accounts may contain `@` (e-mail addresses): the target is split at its
    /// last one.
    fn store() -> Result<Arc<CredentialStore>, Failure> {
        if let Some(store) = STORE.get() {
            return Ok(store.clone());
        }
        let configuration = HashMap::from([("divider", DIVIDER), ("service_no_divider", "true")]);
        let store: Arc<CredentialStore> =
            windows_native_keyring_store::Store::new_with_configuration(&configuration).map_err(failure)?;
        Ok(STORE.get_or_init(|| store).clone())
    }

    const DIVIDER: &str = "@";

    pub(super) fn entry(service: &str, account: &str, _options: Options) -> Result<Entry, Failure> {
        // Local machine: kept across logons on this machine, never roamed with a domain profile.
        let modifiers = HashMap::from([("persistence", "Local")]);
        build(&store()?, service, account, &modifiers)
    }

    pub(super) fn probe(_options: Options) -> Result<(), Failure> {
        store().map(|_| ())
    }

    /// Generic credentials whose target ends in `@<service>`, checked again on the parsed
    /// specifiers.
    pub(super) fn search_service(service: &str, _options: Options) -> Result<Vec<Entry>, Failure> {
        let pattern = format!("^.*{}{}$", regex::escape(DIVIDER), regex::escape(service));
        let spec = HashMap::from([("pattern", pattern.as_str())]);
        let entries = store()?.search(&spec).map_err(failure)?;
        Ok(entries
            .into_iter()
            .filter(|entry| entry.get_specifiers().is_some_and(|(found, _)| found == service))
            .collect())
    }

    pub(super) fn classify(_error: &(dyn std::error::Error + 'static)) -> Option<Error> {
        None
    }

    pub(super) fn forget_on(_kind: Error) {}
}

#[cfg(target_os = "linux")]
mod platform {
    use super::*;
    use std::sync::Mutex;

    /// Connected on first use and dropped after a failure that may come from the connection
    /// (the daemon restarted, the session bus went away), so the next call reconnects.
    static STORE: Mutex<Option<Arc<CredentialStore>>> = Mutex::new(None);

    fn store() -> Result<Arc<CredentialStore>, Failure> {
        let mut guard = STORE.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        if let Some(store) = guard.as_ref() {
            return Ok(store.clone());
        }
        // Opening the session can fail once in ~256 times against kwalletd, which rejects a
        // Diffie-Hellman public key shorter than 128 bytes (a leading zero byte, which
        // secret-service 5.2 does not pad: mitya57/secretstorage#48). Each attempt draws a new
        // key pair, so a few attempts make it vanishingly rare.
        let mut last = None;
        for _ in 0..SESSION_ATTEMPTS {
            match zbus_secret_service_keyring_store::Store::new() {
                Ok(store) => {
                    let store: Arc<CredentialStore> = store;
                    *guard = Some(store.clone());
                    return Ok(store);
                }
                Err(error) => last = Some(error),
            }
        }
        // No daemon owns org.freedesktop.secrets (a headless session, a desktop without a
        // keyring): the store cannot be reached, which is not a platform bug.
        let message = last.map(|error| error.to_string()).unwrap_or_default();
        Err(Failure::new(Error::Unavailable, format!("Secret Service: {message}")))
    }

    const SESSION_ATTEMPTS: usize = 3;

    pub(super) fn entry(service: &str, account: &str, _options: Options) -> Result<Entry, Failure> {
        // What Seahorse / KWallet show for the item.
        let label = format!("{service} ({account})");
        let modifiers = HashMap::from([("label", label.as_str())]);
        build(&store()?, service, account, &modifiers)
    }

    pub(super) fn probe(_options: Options) -> Result<(), Failure> {
        store().map(|_| ())
    }

    /// Items whose `service` attribute is [service], in every collection.
    pub(super) fn search_service(service: &str, _options: Options) -> Result<Vec<Entry>, Failure> {
        let spec = HashMap::from([("service", service)]);
        store()?.search(&spec).map_err(failure)
    }

    /// zbus-secret-service-keyring-store folds a dismissed prompt, a collection still locked
    /// and a missing result into `NoStorageAccess`; the secret-service error inside tells them
    /// apart.
    pub(super) fn classify(error: &(dyn std::error::Error + 'static)) -> Option<Error> {
        use secret_service::Error as S;
        match error.downcast_ref::<S>()? {
            S::Prompt => Some(Error::UserCanceled),
            S::Locked | S::NoResult | S::PromptDisconnected | S::Unavailable => Some(Error::Unavailable),
            // The daemon went away under an open connection (it died, the session is ending): the
            // store is unreachable, not broken. Seen by the torture suite killing gnome-keyring.
            S::Zbus(zbus_error) if daemon_gone(zbus_error) => Some(Error::Unavailable),
            S::ZbusFdo(fdo_error) if daemon_gone_fdo(fdo_error) => Some(Error::Unavailable),
            _ => None,
        }
    }

    const DAEMON_GONE: [&str; 4] = [
        "org.freedesktop.DBus.Error.ServiceUnknown",
        "org.freedesktop.DBus.Error.NameHasNoOwner",
        "org.freedesktop.DBus.Error.NoReply",
        "org.freedesktop.DBus.Error.Disconnected",
    ];

    fn daemon_gone(error: &zbus::Error) -> bool {
        match error {
            zbus::Error::MethodError(name, _, _) => DAEMON_GONE.contains(&name.as_str()),
            zbus::Error::FDO(fdo_error) => daemon_gone_fdo(fdo_error),
            zbus::Error::InputOutput(_) => true,
            _ => false,
        }
    }

    fn daemon_gone_fdo(error: &zbus::fdo::Error) -> bool {
        use zbus::fdo::Error as F;
        matches!(error, F::ServiceUnknown(_) | F::NameHasNoOwner(_) | F::NoReply(_) | F::Disconnected(_))
    }

    pub(super) fn forget_on(kind: Error) {
        if matches!(kind, Error::Unavailable | Error::Platform) {
            *STORE.lock().unwrap_or_else(|poisoned| poisoned.into_inner()) = None;
        }
    }
}

#[cfg(not(any(target_os = "macos", target_os = "windows", target_os = "linux")))]
mod platform {
    use super::*;

    pub(super) fn entry(_service: &str, _account: &str, _options: Options) -> Result<Entry, Failure> {
        Err(Failure::new(Error::Unsupported, "no credential store on this OS"))
    }

    pub(super) fn probe(_options: Options) -> Result<(), Failure> {
        Err(Failure::new(Error::Unsupported, "no credential store on this OS"))
    }

    pub(super) fn search_service(_service: &str, _options: Options) -> Result<Vec<Entry>, Failure> {
        Err(Failure::new(Error::Unsupported, "no credential store on this OS"))
    }

    pub(super) fn classify(_error: &(dyn std::error::Error + 'static)) -> Option<Error> {
        None
    }

    pub(super) fn forget_on(_kind: Error) {}
}

/// Messages must not carry what keyring-core's errors hold: secret bytes, service and account.
#[cfg(test)]
mod message_tests {
    use super::*;

    const CANARY_SECRET: &[u8] = b"canary-secret-6f1e";
    const CANARY_ACCOUNT: &str = "canary.user@example.com";
    const CANARY_SERVICE: &str = "canary-service-91ab";

    fn assert_clean(message: &str) {
        assert!(!message.contains("canary"), "leaks a canary: {message}");
    }

    #[test]
    fn malformed_secrets_do_not_leak_their_bytes() {
        assert_clean(&failure(keyring_core::Error::BadEncoding(CANARY_SECRET.to_vec())).message);
        let platform: keyring_core::error::PlatformError = String::from_utf8_lossy(CANARY_SECRET).into();
        assert_clean(&failure(keyring_core::Error::BadDataFormat(CANARY_SECRET.to_vec(), platform)).message);
    }

    #[test]
    fn ambiguity_does_not_leak_the_matching_entries() {
        let store: Arc<CredentialStore> = keyring_core::mock::Store::new().unwrap();
        let entries = (0..2)
            .map(|_| Entry::new_in_store(&store, CANARY_SERVICE, CANARY_ACCOUNT).unwrap())
            .collect();
        let failure = failure(keyring_core::Error::Ambiguous(entries));
        assert_eq!(failure.kind, Error::Ambiguous);
        assert_clean(&failure.message);
    }

    #[test]
    fn refused_names_do_not_leak_them() {
        assert_clean(&failure(keyring_core::Error::Invalid(CANARY_ACCOUNT.into(), "canary reason".into())).message);
    }
}

#[cfg(all(test, target_os = "linux"))]
mod tests {
    use super::*;

    fn kind_of(error: secret_service::Error) -> Error {
        failure(keyring_core::Error::NoStorageAccess(Box::new(error))).kind
    }

    #[test]
    fn a_dismissed_prompt_is_a_user_cancel() {
        assert_eq!(kind_of(secret_service::Error::Prompt), Error::UserCanceled);
    }

    /// The store reports a dead daemon as `PlatformFailure` (what the torture suite saw).
    fn platform_kind_of(error: secret_service::Error) -> Error {
        failure(keyring_core::Error::PlatformFailure(Box::new(error))).kind
    }

    #[test]
    fn a_daemon_gone_under_an_open_connection_is_unavailable() {
        let fdo = secret_service::Error::ZbusFdo(zbus::fdo::Error::ServiceUnknown("gone".into()));
        assert_eq!(platform_kind_of(fdo), Error::Unavailable);
        let io = secret_service::Error::Zbus(zbus::Error::InputOutput(std::sync::Arc::new(std::io::Error::other("reset"))));
        assert_eq!(platform_kind_of(io), Error::Unavailable);
        let other = secret_service::Error::Zbus(zbus::Error::InvalidReply);
        assert_eq!(platform_kind_of(other), Error::Platform);
    }

    #[test]
    fn a_locked_or_missing_store_is_unavailable() {
        assert_eq!(kind_of(secret_service::Error::Locked), Error::Unavailable);
        assert_eq!(kind_of(secret_service::Error::NoResult), Error::Unavailable);
        assert_eq!(kind_of(secret_service::Error::PromptDisconnected), Error::Unavailable);
    }

    #[test]
    fn an_oversized_secret_is_too_large_and_a_long_name_invalid() {
        let too_large = failure(keyring_core::Error::TooLong("secret".into(), 2560)).kind;
        assert_eq!(too_large, Error::TooLarge);
        let long_name = failure(keyring_core::Error::TooLong("user".into(), 513)).kind;
        assert_eq!(long_name, Error::InvalidArgument);
    }
}
