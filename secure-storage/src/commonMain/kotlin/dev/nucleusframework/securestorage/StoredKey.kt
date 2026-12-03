package dev.nucleusframework.securestorage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.io.encoding.Base64

/** What [StoredKey] needs of a [SecretStore] (an interface so tests can stand in for the platform). */
internal interface StoredKeyStore {
    val service: String

    suspend fun get(account: String): ByteArray?

    suspend fun set(
        account: String,
        secret: ByteArray,
    )

    suspend fun delete(account: String): Boolean
}

internal fun SecretStore.asKeyStore(): StoredKeyStore {
    val store = this
    return object : StoredKeyStore {
        override val service: String = store.service

        override suspend fun get(account: String): ByteArray? = store.get(account)

        override suspend fun set(
            account: String,
            secret: ByteArray,
        ) = store.set(account, secret)

        override suspend fun delete(account: String): Boolean = store.delete(account)
    }
}

/**
 * A raw key of [size] bytes kept in a [SecretStore], for the platforms that encrypt in process
 * (desktop, iOS). Read once, then kept in memory until [delete].
 *
 * Stored as base64 text: KWallet 5's Secret Service mangles bytes above 0x7F
 * (open-source-cooperative/keyring-rs#347), and a key is random bytes.
 *
 * Created under [withKeyCreationLock], checking again inside it: two processes (or two instances)
 * that both found no key would otherwise each write their own, the second replacing the first,
 * and everything the first encrypted would be lost (the race Chromium fixed in crbug 631171).
 */
internal class StoredKey(
    private val store: StoredKeyStore,
    private val name: String,
    private val size: Int,
) {
    private val mutex = Mutex()
    private var cached: ByteArray? = null

    /** The key; created when [create] and there is none, otherwise `null` when there is none. */
    suspend fun get(create: Boolean): ByteArray? =
        mutex.withLock {
            cached?.let { return@withLock it }
            var key = read()
            if (key == null && create) {
                key =
                    withKeyCreationLock("${store.service}\u0000$name") {
                        read() ?: secureRandomBytes(size).also { store.set(name, Base64.encodeToByteArray(it)) }
                    }
            }
            cached = key
            key
        }

    suspend fun delete(): Boolean =
        mutex.withLock {
            cached?.fill(0)
            cached = null
            store.delete(name)
        }

    private suspend fun read(): ByteArray? {
        val stored = store.get(name) ?: return null
        val key = runCatching { Base64.decode(stored) }.getOrNull()
        if (key == null || key.size != size) {
            throw SecureStorageException(
                SecureStorageError.Corrupted,
                "The SafeStorage key '$name' of '${store.service}' is not a base64 $size-byte key",
            )
        }
        return key
    }
}

/**
 * Runs [block] while holding a lock named [name] across the processes of this user (where the
 * platform has several: a file lock on desktop and Android) and within this one. Only key
 * creation needs it; it is never held while waiting for the user.
 */
internal expect suspend fun <T> withKeyCreationLock(
    name: String,
    block: suspend () -> T,
): T

/** [SafeStorage] on the platforms whose key lives in the [SecretStore]: desktop and iOS. */
internal class StoredKeySafeStorageCipher(
    private val store: SecretStore,
    keyName: String,
) : SafeStorageCipher {
    private val key = StoredKey(store.asKeyStore(), keyName, SealedBox.KEY_SIZE)

    override suspend fun isAvailable(): Boolean = SecureStorage.availability(store.options).isAvailable

    override suspend fun encrypt(
        plaintext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray {
        val key = key.get(create = true) ?: throw SecureStorageException(SecureStorageError.Platform, "No key")
        return withContext(Dispatchers.Default) { SealedBox.seal(key, plaintext, associatedData) }
    }

    override suspend fun decrypt(
        ciphertext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray {
        val key =
            key.get(create = false) ?: throw SecureStorageException(
                SecureStorageError.KeyChanged,
                "The SafeStorage key does not exist: it was deleted, or the data comes from another machine",
            )
        return withContext(Dispatchers.Default) { SealedBox.open(key, ciphertext, associatedData) }
    }

    override suspend fun deleteKey(): Boolean = key.delete()
}
