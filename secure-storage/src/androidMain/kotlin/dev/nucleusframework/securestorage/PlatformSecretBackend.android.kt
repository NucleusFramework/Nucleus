package dev.nucleusframework.securestorage

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** One call at a time, off the caller's thread: Keystore operations are binder calls. */
private val androidStoreDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

internal actual val platformSecretBackend: SecretBackend = AndroidKeystoreSecretBackend

/**
 * Android has no OS credential store for apps, so each secret is a file sealed with an AES key of
 * the Android Keystore, which never leaves the secure hardware (or the Keystore daemon).
 *
 * Files live in `noBackupFilesDir/nucleus-secure-storage/<sha256(service)>/<sha256(account)>`:
 * Keystore keys are not backed up, so a backed-up ciphertext could never be decrypted anyway.
 * One key per [SecretAccessibility]; the service and account are the associated data.
 */
internal object AndroidKeystoreSecretBackend : SecretBackend {
    override val backend: SecureStorageBackend
        get() = SecureStorageBackend.AndroidKeystore

    override suspend fun probe(options: SecretStoreOptions) =
        call {
            AndroidSecureStorageContext.require()
            AndroidKeystoreAes.probe()
        }

    override suspend fun set(
        service: String,
        account: String,
        secret: ByteArray,
        options: SecretStoreOptions,
    ): Unit =
        call {
            val sealed =
                AndroidKeystoreAes.seal(
                    alias(options.accessibility),
                    options.accessibility,
                    secret,
                    associatedData(service, account),
                )
            val file = file(service, account)
            file.parentFile?.mkdirs()
            // The app's private storage: no need to restrict the mode further.
            AtomicSecretFile.write(file, sealed, ownerOnly = false)
        }

    override suspend fun get(
        service: String,
        account: String,
        options: SecretStoreOptions,
    ): ByteArray? =
        call {
            val file = file(service, account)
            if (!file.exists()) return@call null
            AndroidKeystoreAes.open(::alias, file.readBytes(), associatedData(service, account))
        }

    override suspend fun delete(
        service: String,
        account: String,
        options: SecretStoreOptions,
    ): Boolean = call { file(service, account).delete() }

    /** The directory of [service], and the Keystore keys of its SafeStorages. */
    override suspend fun clear(
        service: String,
        options: SecretStoreOptions,
    ): Unit =
        call {
            serviceDirectory(service).deleteRecursively()
            AndroidKeystoreAes.deleteKeysStartingWith(safeStorageAliasPrefix(service))
        }

    private fun alias(accessibility: SecretAccessibility): String = "nucleus.secure-storage.${accessibility.name}"

    private fun file(
        service: String,
        account: String,
    ): File = File(serviceDirectory(service), sha256Hex(account))

    private fun serviceDirectory(service: String): File =
        File(File(AndroidSecureStorageContext.require().noBackupFilesDir, "nucleus-secure-storage"), sha256Hex(service))

    private fun associatedData(
        service: String,
        account: String,
    ): ByteArray = "$service\u0000$account".toByteArray(Charsets.UTF_8)

    private suspend fun <T> call(block: () -> T): T =
        withContext(androidStoreDispatcher) {
            try {
                block()
            } catch (e: IOException) {
                throw SecureStorageException(SecureStorageError.Platform, "Secret file: ${e.message}", e)
            }
        }
}
