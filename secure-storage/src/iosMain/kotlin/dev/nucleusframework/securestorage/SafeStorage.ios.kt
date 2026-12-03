package dev.nucleusframework.securestorage

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal actual fun platformSafeStorageCipher(
    service: String,
    keyName: String,
    options: SecretStoreOptions,
): SafeStorageCipher = StoredKeySafeStorageCipher(SecretStore(service, options), keyName)

private val keyCreationLocks = mutableMapOf<String, Mutex>()
private val keyCreationLocksGuard = Mutex()

/**
 * In-process only: an iOS app is one process. An app extension sharing the keychain through an
 * access group is another one, and is not excluded; such apps should create the key from the
 * app before the extension can run.
 */
internal actual suspend fun <T> withKeyCreationLock(
    name: String,
    block: suspend () -> T,
): T {
    val lock = keyCreationLocksGuard.withLock { keyCreationLocks.getOrPut(name) { Mutex() } }
    return lock.withLock { block() }
}
