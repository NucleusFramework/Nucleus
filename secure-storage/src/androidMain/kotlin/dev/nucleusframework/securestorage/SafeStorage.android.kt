package dev.nucleusframework.securestorage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal actual fun platformSafeStorageCipher(
    service: String,
    keyName: String,
    options: SecretStoreOptions,
): SafeStorageCipher = AndroidKeystoreSafeStorageCipher(service, keyName, options)

/**
 * The alias prefix of every SafeStorage key of [service]. Hashed names: an alias built from the
 * raw names would let service `a` claim the keys of service `a/b` when [SecretStore.clear] deletes
 * by prefix.
 */
internal fun safeStorageAliasPrefix(service: String): String = "nucleus.safe-storage/${sha256Hex(service)}/"

/**
 * The key is an Android Keystore key of its own
 * (`nucleus.safe-storage/<sha256(service)>/<sha256(keyName)>/<accessibility>`): it never exists
 * outside the Keystore, so there is nothing to keep in a [SecretStore].
 */
private class AndroidKeystoreSafeStorageCipher(
    service: String,
    keyName: String,
    private val options: SecretStoreOptions,
) : SafeStorageCipher {
    private val aliasPrefix = safeStorageAliasPrefix(service) + sha256Hex(keyName) + "/"

    private fun alias(accessibility: SecretAccessibility) = aliasPrefix + accessibility.name

    override suspend fun isAvailable(): Boolean =
        try {
            withContext(Dispatchers.IO) { AndroidKeystoreAes.probe() }
            true
        } catch (_: SecureStorageException) {
            false
        }

    override suspend fun encrypt(
        plaintext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray =
        withContext(Dispatchers.IO) {
            AndroidKeystoreAes.seal(alias(options.accessibility), options.accessibility, plaintext, associatedData)
        }

    override suspend fun decrypt(
        ciphertext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray = withContext(Dispatchers.IO) { AndroidKeystoreAes.open(::alias, ciphertext, associatedData) }

    override suspend fun deleteKey(): Boolean =
        withContext(Dispatchers.IO) {
            // Every accessibility's key: data sealed under earlier options goes too.
            AndroidKeystoreAes.deleteKeysStartingWith(aliasPrefix) > 0
        }
}
