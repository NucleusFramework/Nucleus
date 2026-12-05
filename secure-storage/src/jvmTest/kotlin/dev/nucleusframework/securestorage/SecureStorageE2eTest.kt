package dev.nucleusframework.securestorage

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Round trips through the real store of the host (Keychain, Credential Manager, Secret Service).
 * Opt-in with `NUCLEUS_SECURE_STORAGE_E2E=1`: it writes to the user's keyring, and a CI runner
 * may have no Secret Service or a keychain that prompts.
 */
class SecureStorageE2eTest {
    private val service = "dev.nucleusframework.securestorage.e2e.${ProcessHandle.current().pid()}"

    private fun requireE2e() {
        assumeTrue("set NUCLEUS_SECURE_STORAGE_E2E=1 to run", System.getenv("NUCLEUS_SECURE_STORAGE_E2E") == "1")
        val availability = runBlocking { SecureStorage.availability() }
        assumeTrue("store unavailable: $availability", availability.isAvailable)
    }

    @Test
    fun secretRoundTrip() =
        runBlocking {
            requireE2e()
            val store = SecretStore(service)
            assertNull(store.get("token"))
            store.setString("token", "première valeur")
            assertEquals("première valeur", store.getString("token"))
            store.set("token", byteArrayOf(0, 1, 2, -1))
            assertContentEquals(byteArrayOf(0, 1, 2, -1), store.get("token"))
            assertTrue(store.contains("token"))
            assertTrue(store.delete("token"))
            assertFalse(store.delete("token"))
            assertNull(store.get("token"))
        }

    @Test
    fun accountsAreIndependent() =
        runBlocking {
            requireE2e()
            val store = SecretStore(service)
            try {
                store.setString("a", "1")
                store.setString("b", "2")
                assertEquals("1", store.getString("a"))
                assertEquals("2", store.getString("b"))
            } finally {
                store.delete("a")
                store.delete("b")
            }
        }

    /**
     * The Flatpak path, run from the host: xdg-desktop-portal answers host apps too (with an
     * empty app id). Opt-in with `NUCLEUS_SECURE_STORAGE_PORTAL=1` on a desktop whose keyring
     * implements the Secret portal backend (GNOME Keyring, KWallet 6).
     */
    @Test
    fun flatpakPortalBackendRoundTrip() =
        runBlocking {
            assumeTrue(System.getenv("NUCLEUS_SECURE_STORAGE_PORTAL") == "1")
            val first = NativeSecureStorageBridge.portalSecret(PORTAL_TIMEOUT_MILLIS, null).secret
            val second = NativeSecureStorageBridge.portalSecret(PORTAL_TIMEOUT_MILLIS, null).secret
            assertTrue(first.isNotEmpty())
            assertContentEquals(first, second, "the portal must hand out the same secret every time")

            val store = FlatpakSecretBackend.instance
            val options = SecretStoreOptions()
            try {
                assertNull(store.get(service, "token", options))
                store.set(service, "token", "flatpak".encodeToByteArray(), options)
                assertEquals("flatpak", store.get(service, "token", options)?.decodeToString())
            } finally {
                store.delete(service, "token", options)
            }
            assertNull(store.get(service, "token", options))
        }

    @Test
    fun safeStorageRoundTripAndShredding() =
        runBlocking {
            requireE2e()
            val safe = SafeStorage(service)
            try {
                assertTrue(safe.isEncryptionAvailable())
                val large = ByteArray(100_000) { it.toByte() }
                val sealed = safe.encrypt(large)
                assertContentEquals(large, safe.decrypt(sealed))
                assertEquals("héllo", safe.decryptString(safe.encryptString("héllo")))
                // Bound to its record: another record's associated data does not open it.
                val bound = safe.encryptString("user 1", "profile:1".encodeToByteArray())
                assertEquals("user 1", safe.decryptString(bound, "profile:1".encodeToByteArray()))
                val moved =
                    assertFailsWith<SecureStorageException> { safe.decrypt(bound, "profile:2".encodeToByteArray()) }
                assertEquals(SecureStorageError.Corrupted, moved.error)
                assertEquals(
                    SecureStorageError.Corrupted,
                    assertFailsWith<SecureStorageException> { safe.decrypt(bound) }.error,
                )
                assertTrue(safe.deleteKey())
                // The key is gone: the data is reported lost, not corrupted.
                val error = assertFailsWith<SecureStorageException> { safe.decrypt(sealed) }
                assertEquals(SecureStorageError.KeyChanged, error.error)
                // A new key is created, under which the old data still does not open.
                safe.encrypt(ByteArray(1))
                val replaced = assertFailsWith<SecureStorageException> { safe.decrypt(sealed) }
                assertEquals(SecureStorageError.KeyChanged, replaced.error)
            } finally {
                safe.deleteKey()
            }
        }

    private companion object {
        const val PORTAL_TIMEOUT_MILLIS = 30_000L
    }
}
