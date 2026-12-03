package dev.nucleusframework.securestorage

/**
 * Encrypts data of any size with a key that never leaves the operating system's secure store,
 * the counterpart of Electron's `safeStorage`: keep the ciphertext wherever you like (a file,
 * a database, preferences); only this app, on this machine and this user account, can decrypt it.
 *
 * ```kotlin
 * val safe = SafeStorage("com.example.app")
 * file.writeBytes(safe.encryptString(json, associatedData = "profile:$userId".encodeToByteArray()))
 * val json = safe.decryptString(file.readBytes(), associatedData = "profile:$userId".encodeToByteArray())
 * ```
 *
 * | Platform | Key | Cipher |
 * |---|---|---|
 * | macOS, Windows, Linux | 256-bit key in the [SecretStore] of [service] | AES-256-GCM (cryptography-kotlin, JDK) |
 * | iOS | 256-bit key in the keychain | AES-256-GCM (cryptography-kotlin, CryptoKit) |
 * | Android | Non-exportable Android Keystore key | AES-256-GCM in the Keystore |
 *
 * **Bind ciphertexts to where they belong.** `associatedData` is authenticated, not encrypted:
 * pass the same bytes to [decrypt], or it fails with [SecureStorageError.Corrupted]. Naming the
 * record (a user id, a file name, a column) keeps a ciphertext from being moved to another record
 * and decrypted there. It is not stored in the ciphertext.
 *
 * **Keys.** The key is created by the first [encrypt], under a lock shared by the app's
 * processes, so two processes starting together end up with the same key. The ciphertext format
 * is versioned and records which key sealed it: data whose key was deleted or replaced fails with
 * [SecureStorageError.KeyChanged] rather than [SecureStorageError.Corrupted]. [deleteKey] makes
 * every ciphertext of this key unreadable for good (crypto-shredding). One key safely seals up to
 * 2^32 messages (random 96-bit nonces, NIST SP 800-38D §8.3): far beyond what an app stores, but
 * call [deleteKey] and re-encrypt if you ever approach it.
 *
 * **What it hides.** The content, not its length: a ciphertext is the plaintext's length plus a
 * fixed overhead. Ciphertexts are not meant to move between platforms.
 *
 * @property service the [SecretStore] service that keeps the key, usually the app's id
 * @property keyName the account name of the key in that store
 * @property options how the key is kept
 */
@ExperimentalNucleusSecureStorageApi
public class SafeStorage(
    public val service: String,
    public val keyName: String = DEFAULT_KEY_NAME,
    public val options: SecretStoreOptions = SecretStoreOptions(),
) {
    init {
        validateName(service, "service")
        validateName(keyName, "key name")
    }

    private val cipher: SafeStorageCipher by lazy { platformSafeStorageCipher(service, keyName, options) }

    /** Whether [encrypt] and [decrypt] can work now (the secure store answers). */
    public suspend fun isEncryptionAvailable(): Boolean = cipher.isAvailable()

    /**
     * Encrypts [plaintext], creating the key on first use, binding it to [associatedData].
     *
     * @throws SecureStorageException when the key cannot be read or created
     */
    public suspend fun encrypt(
        plaintext: ByteArray,
        associatedData: ByteArray? = null,
    ): ByteArray = cipher.encrypt(plaintext, associatedData ?: NO_ASSOCIATED_DATA)

    /**
     * Decrypts what [encrypt] returned, given the same [associatedData].
     *
     * @throws SecureStorageException with [SecureStorageError.KeyChanged] when the key that
     * encrypted [ciphertext] is gone (deleted, replaced, lost by the platform), with
     * [SecureStorageError.Corrupted] when [ciphertext] was altered, is not a ciphertext of ours,
     * or [associatedData] differs from the one it was encrypted with
     */
    public suspend fun decrypt(
        ciphertext: ByteArray,
        associatedData: ByteArray? = null,
    ): ByteArray = cipher.decrypt(ciphertext, associatedData ?: NO_ASSOCIATED_DATA)

    /**
     * [encrypt] of the UTF-8 bytes of [value]. The bytes are wiped once encrypted; [value] cannot be.
     *
     * @throws SecureStorageException when the key cannot be read or created
     */
    public suspend fun encryptString(
        value: String,
        associatedData: ByteArray? = null,
    ): ByteArray {
        val bytes = value.encodeToByteArray()
        return try {
            encrypt(bytes, associatedData)
        } finally {
            bytes.fill(0)
        }
    }

    /**
     * [decrypt], decoded as UTF-8. The bytes are wiped once decoded; the returned `String` cannot be.
     *
     * @throws SecureStorageException as [decrypt]
     */
    public suspend fun decryptString(
        ciphertext: ByteArray,
        associatedData: ByteArray? = null,
    ): String {
        val bytes = decrypt(ciphertext, associatedData)
        return try {
            bytes.decodeToString()
        } finally {
            bytes.fill(0)
        }
    }

    /**
     * Deletes the key: everything it encrypted becomes unreadable, and the next [encrypt]
     * creates a new one. Returns whether there was a key.
     *
     * @throws SecureStorageException when the store refused or could not be reached
     */
    public suspend fun deleteKey(): Boolean = cipher.deleteKey()

    override fun toString(): String = "SafeStorage(service=$service, keyName=$keyName, options=$options)"

    /** Defaults. */
    public companion object {
        /** The account name the key is stored under when none is given. */
        public const val DEFAULT_KEY_NAME: String = "nucleus.safe-storage"
    }
}

private val NO_ASSOCIATED_DATA = ByteArray(0)

/** What each platform implements behind [SafeStorage]. */
internal interface SafeStorageCipher {
    suspend fun isAvailable(): Boolean

    suspend fun encrypt(
        plaintext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray

    suspend fun decrypt(
        ciphertext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray

    suspend fun deleteKey(): Boolean
}

internal expect fun platformSafeStorageCipher(
    service: String,
    keyName: String,
    options: SecretStoreOptions,
): SafeStorageCipher

internal fun corrupted(message: String): SecureStorageException =
    SecureStorageException(SecureStorageError.Corrupted, message)
