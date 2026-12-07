package dev.nucleusframework.securestorage

/** The system store that keeps the secrets of this platform. New entries may be added. */
@ExperimentalNucleusSecureStorageApi
public enum class SecureStorageBackend {
    /** macOS: the legacy file-based keychain (`login.keychain-db`), usable unsigned and sandboxed. */
    MacOsKeychain,

    /**
     * macOS (opt-in with [SecretStoreOptions.macOsDataProtectionKeychain]) and iOS: the Data
     * Protection keychain. On macOS it needs a build signed with a Team ID and a
     * `keychain-access-groups` entitlement.
     */
    DataProtectionKeychain,

    /** Windows: the Credential Manager (generic credentials, local-machine persistence). */
    WindowsCredentialManager,

    /**
     * Windows, packaged apps (opt-in with [SecretStoreOptions.windowsPackageStore]): files in the
     * package's `LocalState`, sealed with DPAPI and deleted with the app. Needs package identity
     * (an MSIX / AppX install).
     */
    WindowsPackageStore,

    /** Linux: the freedesktop Secret Service (GNOME Keyring, KWallet, KeePassXC…) over D-Bus. */
    SecretService,

    /** Linux inside a Flatpak: a file store encrypted with the app's secret from the Secret portal. */
    FlatpakSecretPortal,

    /** Android: files encrypted with a non-exportable AES key of the Android Keystore. */
    AndroidKeystore,

    /** No store on this OS, or the native library did not load. */
    None,
}

/**
 * When a secret can be read, and whether it may move to another device. Honoured where the
 * platform has the notion: iOS and the macOS Data Protection keychain (`kSecAttrAccessible`),
 * Android 15+ (`setUnlockedDeviceRequired`; below 15 the `WhenUnlocked*` levels behave like
 * `AfterFirstUnlock*`, the flag being broken there). Ignored by the macOS legacy keychain (it
 * protects items with ACLs, not data protection classes), Windows and Linux. Secrets never leave
 * the device on Android and desktop whatever the level; `ThisDeviceOnly` keeps iOS on par by
 * keeping items out of backups restored on another device.
 */
@ExperimentalNucleusSecureStorageApi
public enum class SecretAccessibility {
    /** Readable once the device was unlocked after boot, also in the background afterwards. */
    AfterFirstUnlock,

    /** As [AfterFirstUnlock], never migrated to another device by a backup. */
    AfterFirstUnlockThisDeviceOnly,

    /** Readable only while the device is unlocked. */
    WhenUnlocked,

    /**
     * As [WhenUnlocked], never migrated to another device by a backup. The default: the most
     * restrictive level that suits an app in the foreground (Apple's advice). Work that runs while
     * the device is locked (sync, push handlers, iOS prewarming) needs [AfterFirstUnlockThisDeviceOnly].
     */
    WhenUnlockedThisDeviceOnly,
}

/**
 * How a [SecretStore] (and a [SafeStorage] key) is kept.
 *
 * @property accessibility when the secret can be read, where the platform supports it
 * @property macOsDataProtectionKeychain on macOS, use the Data Protection keychain instead of the
 * legacy file keychain. It needs a build signed with a Team ID whose entitlements list a
 * `keychain-access-groups` (otherwise every call fails with [SecureStorageError.AccessDenied]);
 * ad-hoc and unsigned runs (`gradlew run`) must keep the default. Ignored elsewhere.
 * @property windowsPackageStore on Windows, keep the secrets in the app's package instead of the
 * Credential Manager: files in the package's `LocalState`, sealed with DPAPI, deleted when the app
 * is uninstalled, without the Credential Manager's 2560-byte limit. It needs package identity (an
 * MSIX / AppX install; otherwise every call fails with [SecureStorageError.AccessDenied]), so
 * unpackaged runs (`gradlew run`, NSIS, MSI) must keep the default. Like the Credential Manager it
 * protects against other users and offline access, not against other processes of the same user:
 * a full-trust app has no OS-enforced boundary of its own. Ignored elsewhere.
 */
@ExperimentalNucleusSecureStorageApi
public class SecretStoreOptions(
    public val accessibility: SecretAccessibility = SecretAccessibility.WhenUnlockedThisDeviceOnly,
    public val macOsDataProtectionKeychain: Boolean = false,
    public val windowsPackageStore: Boolean = false,
) {
    override fun equals(other: Any?): Boolean =
        other is SecretStoreOptions &&
            other.accessibility == accessibility &&
            other.macOsDataProtectionKeychain == macOsDataProtectionKeychain &&
            other.windowsPackageStore == windowsPackageStore

    override fun hashCode(): Int =
        (accessibility.hashCode() * 31 + macOsDataProtectionKeychain.hashCode()) * 31 + windowsPackageStore.hashCode()

    override fun toString(): String =
        "SecretStoreOptions(accessibility=$accessibility, macOsDataProtectionKeychain=$macOsDataProtectionKeychain, " +
            "windowsPackageStore=$windowsPackageStore)"
}

/**
 * Why a secure storage call failed. New entries may be added: keep an `else` branch when
 * matching on it.
 */
@ExperimentalNucleusSecureStorageApi
public enum class SecureStorageError {
    /** This platform has no store, or the native library did not load. */
    Unsupported,

    /**
     * The store exists but cannot be reached now: no Secret Service daemon (headless Linux), a
     * locked keychain or device, or a prompt that did not complete within the prompt timeout
     * (Linux). After a timeout the outcome of a write is unknown: it may still complete.
     */
    Unavailable,

    /** The store refused the app: missing entitlement, wrong keychain password, ACL denied. */
    AccessDenied,

    /** The user dismissed a prompt of the store (keychain password, collection unlock). */
    UserCanceled,

    /** Several credentials match the service and account (another app wrote one too). */
    Ambiguous,

    /** The secret exceeds the store's limit (Windows: 2560 bytes). Use [SafeStorage] for large data. */
    TooLarge,

    /** The service or account name is not accepted by the store. */
    InvalidArgument,

    /** Stored data cannot be read back: it was altered, truncated, or is not a ciphertext of ours. */
    Corrupted,

    /**
     * The data was encrypted with a key that is no longer the store's: the [SafeStorage] key was
     * deleted or replaced, the Android Keystore lost its key (lock screen removed on some devices,
     * app data restored elsewhere), or the Flatpak portal now hands out another secret (the user
     * switched keyring, KWallet 6.2.0). The data is lost for good: delete it and ask the user again.
     *
     * Read from the data's unauthenticated header, so it is a diagnosis, not a proof: altered data
     * may also report it.
     */
    KeyChanged,

    /** Any other failure of the platform; see the message. */
    Platform,
}

/**
 * A failed secure storage call. Its message never carries a secret, and no account name.
 *
 * @property error why it failed
 */
@ExperimentalNucleusSecureStorageApi
public class SecureStorageException(
    public val error: SecureStorageError,
    message: String? = null,
    cause: Throwable? = null,
) : Exception(message ?: error.name, cause)

/**
 * Whether the store of this platform can be used right now.
 *
 * @property backend the store this platform uses
 * @property error why it cannot, `null` when it can
 * @property message the platform's explanation of [error], when it gave one
 */
@ExperimentalNucleusSecureStorageApi
public class SecureStorageAvailability(
    public val backend: SecureStorageBackend,
    public val error: SecureStorageError?,
    public val message: String? = null,
) {
    /** Whether secrets can be stored and read now. */
    public val isAvailable: Boolean
        get() = error == null

    override fun toString(): String = "SecureStorageAvailability(backend=$backend, error=$error, message=$message)"
}
