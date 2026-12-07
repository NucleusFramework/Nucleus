package dev.nucleusframework.securestorage

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Windows package store with real DPAPI and a stand-in package identity (this JVM has none).
 * The packaged run, with a real identity, is `scripts/secure-storage-windows-package-e2e.ps1`.
 */
class WindowsPackageSecretBackendTest {
    private val localAppData: Path = Files.createTempDirectory("nucleus-package-store")
    private val root: Path =
        localAppData
            .resolve("Packages")
            .resolve(FAMILY)
            .resolve("LocalState")
            .resolve("nucleus-secure-storage")

    private fun backend() = WindowsPackageSecretBackend(localAppData) { FAMILY }

    @BeforeTest
    fun requireWindows() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        assumeTrue("native library not loaded", NativeSecureStorageBridge.isLoaded)
    }

    @AfterTest
    fun cleanUp() {
        localAppData.toFile().deleteRecursively()
    }

    @Test
    fun roundTripInThePackageLocalState() {
        val store = backend()
        assertNull(store.getNow("app", "token"))
        store.setNow("app", "token", "v1".encodeToByteArray())
        assertEquals("v1", store.getNow("app", "token")?.decodeToString())
        // A new instance (a new process) reads it back.
        assertEquals("v1", backend().getNow("app", "token")?.decodeToString())
        assertTrue(Files.isRegularFile(root.resolve(sha256Hex("app")).resolve(sha256Hex("token"))))
        store.setNow("app", "token", "v2".encodeToByteArray())
        assertEquals("v2", store.getNow("app", "token")?.decodeToString())
        assertTrue(store.deleteNow("app", "token"))
        assertFalse(store.deleteNow("app", "token"))
        assertNull(store.getNow("app", "token"))
    }

    @Test
    fun noPlaintextOnDisk() {
        backend().setNow("app", "token", "plaintext-marker".encodeToByteArray())
        val leaked =
            Files
                .walk(root)
                .filter(Files::isRegularFile)
                .anyMatch { String(Files.readAllBytes(it), Charsets.ISO_8859_1).contains("plaintext-marker") }
        assertFalse(leaked)
    }

    /** Past the Credential Manager's 2560-byte limit. */
    @Test
    fun largeSecrets() {
        val large = ByteArray(1_000_000) { (it * 31).toByte() }
        backend().setNow("app", "large", large)
        assertContentEquals(large, backend().getNow("app", "large"))
    }

    @Test
    fun aFileMovedToAnotherNameDoesNotOpen() {
        val store = backend()
        store.setNow("app", "a", "secret-of-a".encodeToByteArray())
        store.setNow("app", "b", "secret-of-b".encodeToByteArray())
        val a = root.resolve(sha256Hex("app")).resolve(sha256Hex("a"))
        val b = root.resolve(sha256Hex("app")).resolve(sha256Hex("b"))
        Files.copy(a, b, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        val error = assertFailsWith<SecureStorageException> { store.getNow("app", "b") }
        assertEquals(SecureStorageError.Corrupted, error.error)
    }

    @Test
    fun alteredOrForeignFilesAreCorrupted() {
        val store = backend()
        store.setNow("app", "token", "v1".encodeToByteArray())
        val file = root.resolve(sha256Hex("app")).resolve(sha256Hex("token"))
        val bytes = Files.readAllBytes(file)
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1).toByte()
        Files.write(file, bytes)
        assertEquals(
            SecureStorageError.Corrupted,
            assertFailsWith<SecureStorageException> {
                store.getNow("app", "token")
            }.error,
        )
        Files.write(file, byteArrayOf(9, 9, 9))
        assertEquals(
            SecureStorageError.Corrupted,
            assertFailsWith<SecureStorageException> {
                store.getNow("app", "token")
            }.error,
        )
        Files.write(file, ByteArray(0))
        assertEquals(
            SecureStorageError.Corrupted,
            assertFailsWith<SecureStorageException> {
                store.getNow("app", "token")
            }.error,
        )
    }

    /** A blob of the Flatpak store (or another DPAPI user of this account) is not one of ours. */
    @Test
    fun aRawDpapiBlobOfTheSameUserIsRefused() {
        val store = backend()
        store.setNow("app", "token", "v1".encodeToByteArray())
        val file = root.resolve(sha256Hex("app")).resolve(sha256Hex("token"))
        val foreign =
            NativeSecureStorageBridge.dpapi(
                true,
                "v1".encodeToByteArray(),
                "app\u0000token".encodeToByteArray(),
            )
        Files.write(file, byteArrayOf(1) + foreign)
        assertEquals(
            SecureStorageError.Corrupted,
            assertFailsWith<SecureStorageException> {
                store.getNow("app", "token")
            }.error,
        )
    }

    @Test
    fun clearDeletesOneServiceOnly() {
        val store = backend()
        store.setNow("app", "a", byteArrayOf(1))
        store.setNow("app", "b", byteArrayOf(2))
        store.setNow("other", "a", byteArrayOf(3))
        store.clearNow("app")
        assertNull(store.getNow("app", "a"))
        assertNull(store.getNow("app", "b"))
        assertEquals(3, store.getNow("other", "a")?.single()?.toInt())
    }

    /** This test JVM has no package identity: opting in is refused cleanly, nothing is written. */
    @Test
    fun withoutPackageIdentityTheOptInIsAccessDenied() =
        runBlocking {
            val options = SecretStoreOptions(windowsPackageStore = true)
            val availability = SecureStorage.availability(options)
            assertEquals(SecureStorageBackend.WindowsPackageStore, availability.backend)
            assertEquals(SecureStorageError.AccessDenied, availability.error)
            val store = SecretStore("dev.nucleusframework.securestorage.package-test", options)
            assertEquals(
                SecureStorageError.AccessDenied,
                assertFailsWith<SecureStorageException> { store.get("x") }.error,
            )
            assertEquals(
                SecureStorageError.AccessDenied,
                assertFailsWith<SecureStorageException> { store.setString("x", "y") }.error,
            )
            // The default options still go to the Credential Manager.
            assertEquals(SecureStorageBackend.WindowsCredentialManager, SecureStorage.availability().backend)
        }

    private companion object {
        const val FAMILY = "Nucleus.Test_0123456789abc"
    }
}
