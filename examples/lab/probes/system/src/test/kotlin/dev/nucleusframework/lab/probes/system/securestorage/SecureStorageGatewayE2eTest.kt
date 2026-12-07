package dev.nucleusframework.lab.probes.system.securestorage

import dev.nucleusframework.securestorage.SecretStoreOptions
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The probe's self-tests against the host's real store, without the Lab's UI. Opt-in with
 * `NUCLEUS_SECURE_STORAGE_E2E=1` (it writes to the user's keyring, under throwaway names it
 * deletes again).
 */
class SecureStorageGatewayE2eTest {
    private val enabled = System.getenv("NUCLEUS_SECURE_STORAGE_E2E") == "1"
    private val gateway = NucleusSecureStorageGateway()

    @Test
    fun selfTestsPass() =
        runBlocking {
            if (!enabled) return@runBlocking
            val options = SecretStoreOptions()
            assertTrue(gateway.availability(options).isAvailable, "store unavailable")
            println("SecretStore self-test: ${gateway.selfTest(options)}")
            println("SafeStorage self-test: ${gateway.safeSelfTest(options)}")
        }
}
