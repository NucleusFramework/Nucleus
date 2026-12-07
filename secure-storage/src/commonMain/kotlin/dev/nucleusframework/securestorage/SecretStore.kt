package dev.nucleusframework.securestorage

/**
 * Small secrets (tokens, passwords, keys) kept by the operating system's credential store,
 * addressed by a [service] and an account name.
 *
 * | Platform | Store |
 * |---|---|
 * | macOS | Keychain (legacy file keychain, or the Data Protection keychain on request) |
 * | Windows | Credential Manager |
 * | Linux | Secret Service (GNOME Keyring, KWallet…); the Secret portal inside a Flatpak |
 * | iOS | Data Protection keychain |
 * | Android | Files encrypted with an Android Keystore key |
 *
 * ```kotlin
 * val store = SecretStore("com.example.app")
 * store.setString("refresh-token", token)
 * val token = store.getString("refresh-token") // null when absent
 * store.clear() // on sign-out: every secret of the service
 * ```
 *
 * **What it protects against.** Other users of the machine, and anyone reading the disk (a
 * stolen laptop, a backup): the secrets are encrypted by the OS store and tied to this user
 * (and, on Android and with `ThisDeviceOnly` on iOS, to this device). Not against other apps
 * running as the same user on desktop, which the OS stores do not isolate from each other
 * (Credential Manager, Secret Service, a legacy keychain item the user allowed).
 *
 * **Names are not secret.** The service and account names are stored in the clear on several
 * platforms (Secret Service attributes and labels, Credential Manager targets, keychain
 * attributes): use identifiers, not e-mail addresses or anything sensitive. A reverse-DNS
 * service (`com.example.app`) keeps apps apart; on Windows it may not contain `@`.
 *
 * **Calls.** Every call may block on the system store (D-Bus, a keychain prompt): the calls
 * suspend, run off the caller's thread (they are main-safe) and one at a time per process.
 * Cancelling the caller returns at once, but a call already inside the OS store cannot be
 * stopped: a write may still complete. `get` returns `null` only when there is no secret; a
 * store that cannot be read throws instead.
 *
 * **Memory.** A returned array belongs to the caller, who may `fill(0)` it once used; `set`
 * keeps no reference to the array it is given. The `String` helpers are conveniences: a `String`
 * cannot be wiped, so prefer the `ByteArray` forms for long-lived secrets.
 *
 * Secrets survive the app's uninstallation everywhere but on Android: call [clear] when the user
 * signs out, and on the first launch after a reinstall (detected with a flag in ordinary
 * preferences, which uninstalling removes) to drop what a previous install left in the keychain.
 *
 * Desktop stores limit the size of one secret (2560 bytes on Windows): keep large data in a file
 * encrypted with [SafeStorage].
 *
 * @property service the namespace of the secrets, usually the app's id; not empty
 * @property options how the secrets are kept
 */
@ExperimentalNucleusSecureStorageApi
public class SecretStore(
    public val service: String,
    public val options: SecretStoreOptions = SecretStoreOptions(),
) {
    init {
        validateName(service, "service")
    }

    /**
     * Creates or replaces the secret of [account].
     *
     * @throws SecureStorageException when the store refused or could not be reached
     */
    public suspend fun set(
        account: String,
        secret: ByteArray,
    ) {
        validateName(account, "account")
        platformSecretBackend.set(service, account, secret, options)
    }

    /**
     * The secret of [account], `null` when there is none.
     *
     * @throws SecureStorageException when the store refused or could not be reached
     */
    public suspend fun get(account: String): ByteArray? {
        validateName(account, "account")
        return platformSecretBackend.get(service, account, options)
    }

    /**
     * Deletes the secret of [account]. Returns whether there was one.
     *
     * @throws SecureStorageException when the store refused or could not be reached
     */
    public suspend fun delete(account: String): Boolean {
        validateName(account, "account")
        return platformSecretBackend.delete(service, account, options)
    }

    /**
     * Deletes every secret of [service], [SafeStorage] keys of the service included (whatever
     * their accessibility). Secrets of other services are not touched.
     *
     * @throws SecureStorageException when the store refused or could not be reached
     */
    public suspend fun clear() {
        platformSecretBackend.clear(service, options)
    }

    /**
     * Whether [account] has a secret.
     *
     * @throws SecureStorageException when the store refused or could not be reached
     */
    public suspend fun contains(account: String): Boolean = get(account)?.also { it.fill(0) } != null

    /**
     * [set] with the UTF-8 bytes of [value]. The bytes are wiped once stored; [value] cannot be.
     *
     * @throws SecureStorageException when the store refused or could not be reached
     */
    public suspend fun setString(
        account: String,
        value: String,
    ) {
        val bytes = value.encodeToByteArray()
        try {
            set(account, bytes)
        } finally {
            bytes.fill(0)
        }
    }

    /**
     * [get], decoded as UTF-8. The bytes are wiped once decoded; the returned `String` cannot be.
     *
     * @throws SecureStorageException when the store refused or could not be reached
     */
    public suspend fun getString(account: String): String? {
        val bytes = get(account) ?: return null
        return try {
            bytes.decodeToString()
        } finally {
            bytes.fill(0)
        }
    }

    override fun toString(): String = "SecretStore(service=$service, options=$options)"
}

/** The store of this platform, and whether it can be used. */
@ExperimentalNucleusSecureStorageApi
public object SecureStorage {
    /** The store this platform uses ([SecureStorageBackend.None] when there is none). */
    public val backend: SecureStorageBackend
        get() = platformSecretBackend.backend

    /**
     * Whether the store answers right now, without reading or writing any secret. Ask before
     * offering "remember me" rather than after a failed [SecretStore.set]: a headless Linux
     * session has no Secret Service. There is no fallback to an unprotected store: when this
     * says unavailable, secrets cannot be kept.
     */
    public suspend fun availability(options: SecretStoreOptions = SecretStoreOptions()): SecureStorageAvailability {
        val backend = platformSecretBackend
        return try {
            backend.probe(options)
            SecureStorageAvailability(backend.backendFor(options), null)
        } catch (e: SecureStorageException) {
            SecureStorageAvailability(backend.backendFor(options), e.error, e.message)
        }
    }
}

/** What each platform implements. Names are validated before any call. */
internal interface SecretBackend {
    val backend: SecureStorageBackend

    /** The store [options] select (macOS: the legacy or the Data Protection keychain). */
    fun backendFor(options: SecretStoreOptions): SecureStorageBackend = backend

    /** @throws SecureStorageException when the store cannot be used */
    suspend fun probe(options: SecretStoreOptions)

    suspend fun set(
        service: String,
        account: String,
        secret: ByteArray,
        options: SecretStoreOptions,
    )

    suspend fun get(
        service: String,
        account: String,
        options: SecretStoreOptions,
    ): ByteArray?

    suspend fun delete(
        service: String,
        account: String,
        options: SecretStoreOptions,
    ): Boolean

    /** Deletes every secret of [service], SafeStorage keys included. */
    suspend fun clear(
        service: String,
        options: SecretStoreOptions,
    )
}

internal expect val platformSecretBackend: SecretBackend

/**
 * Non-empty, without NUL, valid Unicode:
 * - NUL is the separator of the associated data `service NUL account` (Flatpak and Android files),
 *   which must parse one way only (RFC 5116 §3.3);
 * - an unpaired surrogate has no UTF-8 form: every store encodes names to UTF-8, which replaces
 *   it, so `"a\uD800"` and `"a\uDFFF"` would address the same secret (found by the torture suite).
 */
internal fun validateName(
    value: String,
    what: String,
) {
    require(value.isNotEmpty()) { "The $what must not be empty" }
    require('\u0000' !in value) { "The $what must not contain NUL characters" }
    require(!value.hasUnpairedSurrogate()) { "The $what must be valid Unicode: it has an unpaired surrogate" }
}

internal fun String.hasUnpairedSurrogate(): Boolean {
    var i = 0
    while (i < length) {
        val c = this[i]
        when {
            c.isHighSurrogate() -> if (i + 1 < length && this[i + 1].isLowSurrogate()) i++ else return true
            c.isLowSurrogate() -> return true
        }
        i++
    }
    return false
}
