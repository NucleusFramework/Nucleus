package dev.nucleusframework.lab.probes.system.securestorage

import dev.nucleusframework.securestorage.SafeStorage
import dev.nucleusframework.securestorage.SecretStore
import dev.nucleusframework.securestorage.SecretStoreOptions
import dev.nucleusframework.securestorage.SecureStorage
import dev.nucleusframework.securestorage.SecureStorageAvailability
import dev.nucleusframework.securestorage.SecureStorageError
import dev.nucleusframework.securestorage.SecureStorageException
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import kotlin.random.Random

/** Port over `secure-storage`. Self-tests throw [IllegalStateException] when a step disagrees with the contract. */
interface SecureStorageGateway {
    suspend fun availability(options: SecretStoreOptions): SecureStorageAvailability

    suspend fun write(
        options: SecretStoreOptions,
        account: String,
        value: String,
    )

    suspend fun read(
        options: SecretStoreOptions,
        account: String,
    ): String?

    suspend fun delete(
        options: SecretStoreOptions,
        account: String,
    ): Boolean

    /** Returns a summary of the steps that passed. */
    suspend fun selfTest(options: SecretStoreOptions): String

    /** Returns a summary of the steps that passed. */
    suspend fun safeSelfTest(options: SecretStoreOptions): String
}

@ContributesBinding(AppScope::class)
@Inject
class NucleusSecureStorageGateway : SecureStorageGateway {
    private fun store(options: SecretStoreOptions) = SecretStore(SecureStorageState.SERVICE, options)

    override suspend fun availability(options: SecretStoreOptions): SecureStorageAvailability =
        SecureStorage.availability(options)

    override suspend fun write(
        options: SecretStoreOptions,
        account: String,
        value: String,
    ) = store(options).setString(account, value)

    override suspend fun read(
        options: SecretStoreOptions,
        account: String,
    ): String? = store(options).getString(account)

    override suspend fun delete(
        options: SecretStoreOptions,
        account: String,
    ): Boolean = store(options).delete(account)

    override suspend fun selfTest(options: SecretStoreOptions): String {
        val store = store(options)
        val account = "lab-self-test-${System.nanoTime()}"
        val bytes = Random.nextBytes(SECRET_SIZE)
        try {
            check(store.get(account) == null) { "a fresh account already has a secret" }
            store.set(account, bytes)
            check(store.get(account).contentEquals(bytes)) { "binary secret did not read back" }
            store.setString(account, "écrasé ✓")
            check(store.getString(account) == "écrasé ✓") { "overwrite with UTF-8 text did not read back" }
            check(store.delete(account)) { "delete of an existing secret returned false" }
            check(!store.delete(account)) { "second delete returned true" }
            check(store.get(account) == null) { "a deleted secret still reads" }
            // clear() on a service of its own, so the Lab's own secrets stay.
            val scratch = SecretStore("${SecureStorageState.SERVICE}.self-test", options)
            scratch.setString("a", "1")
            scratch.setString("b", "2")
            scratch.clear()
            check(scratch.get("a") == null && scratch.get("b") == null) { "clear() left secrets behind" }
        } finally {
            runCatching { store.delete(account) }
        }
        return "binary + UTF-8 round trips, overwrite, delete, missing → null, clear"
    }

    override suspend fun safeSelfTest(options: SecretStoreOptions): String {
        val safe =
            SafeStorage(SecureStorageState.SERVICE, keyName = "lab-self-test-${System.nanoTime()}", options = options)
        val plaintext = Random.nextBytes(SAFE_SIZE)
        try {
            check(safe.isEncryptionAvailable()) { "isEncryptionAvailable() is false" }
            val sealed = safe.encrypt(plaintext)
            check(safe.decrypt(sealed).contentEquals(plaintext)) { "decrypt(encrypt(x)) != x" }
            val tampered = sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
            check(refusedAs(SecureStorageError.Corrupted) { safe.decrypt(tampered) }) {
                "a tampered ciphertext was not refused as Corrupted"
            }
            val bound = safe.encrypt(plaintext, associatedData = "record:1".encodeToByteArray())
            check(refusedAs(SecureStorageError.Corrupted) { safe.decrypt(bound, "record:2".encodeToByteArray()) }) {
                "a ciphertext opened with another record's associated data"
            }
            check(safe.deleteKey()) { "deleteKey() found no key" }
            check(refusedAs(SecureStorageError.KeyChanged) { safe.decrypt(sealed) }) {
                "a ciphertext was not refused as KeyChanged after deleteKey()"
            }
            safe.encrypt(ByteArray(1)) // a new key
            check(refusedAs(SecureStorageError.KeyChanged) { safe.decrypt(sealed) }) {
                "a ciphertext of the old key was not refused as KeyChanged under the new key"
            }
            return "${SAFE_SIZE / KILOBYTE} kB round trip (${sealed.size - plaintext.size} bytes overhead), " +
                "tamper and other associated data → Corrupted, deleteKey and new key → KeyChanged"
        } finally {
            runCatching { safe.deleteKey() }
        }
    }

    private suspend fun refusedAs(
        error: SecureStorageError,
        block: suspend () -> Unit,
    ): Boolean =
        try {
            block()
            false
        } catch (e: SecureStorageException) {
            e.error == error
        }

    private companion object {
        const val SECRET_SIZE = 64
        const val KILOBYTE = 1024
        const val SAFE_SIZE = 256 * KILOBYTE
    }
}
