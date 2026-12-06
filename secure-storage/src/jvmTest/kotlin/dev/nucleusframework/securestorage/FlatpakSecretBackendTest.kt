package dev.nucleusframework.securestorage

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Flatpak file store with a stand-in for the Secret portal. */
class FlatpakSecretBackendTest {
    private val root: Path = Files.createTempDirectory("nucleus-flatpak-store")

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private fun backend(
        secret: ByteArray,
        returnedToken: String? = null,
        received: MutableList<String?> = mutableListOf(),
    ) = FlatpakSecretBackend(root) { token ->
        received += token
        NativeSecureStorageBridge.PortalAnswer(secret.copyOf(), returnedToken)
    }

    @Test
    fun roundTripsThroughFilesAnotherInstanceCanRead() {
        backend(SECRET_A).setNow("app", "token", "v1".encodeToByteArray())
        assertEquals("v1", backend(SECRET_A).getNow("app", "token")?.decodeToString())
        assertNull(backend(SECRET_A).getNow("app", "other"))
        assertTrue(backend(SECRET_A).deleteNow("app", "token"))
        assertFalse(backend(SECRET_A).deleteNow("app", "token"))
    }

    @Test
    fun filesAreOwnerOnlyAndHoldNoPlaintext() {
        backend(SECRET_A).setNow("app", "token", "plaintext-marker".encodeToByteArray())
        val file =
            Files
                .walk(root)
                .filter { Files.isRegularFile(it) }
                .findFirst()
                .get()
        // The store runs on Linux; the file logic is also checked where there are no POSIX modes.
        if ("posix" in root.fileSystem.supportedFileAttributeViews()) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.parent)))
        }
        assertFalse(String(Files.readAllBytes(file), Charsets.ISO_8859_1).contains("plaintext-marker"))
    }

    /** KWallet 6.2.0, or a switched keyring backend: the portal hands out another secret. */
    @Test
    fun anotherPortalSecretIsKeyChangedAndDeletable() {
        backend(SECRET_A).setNow("app", "token", "v1".encodeToByteArray())
        val changed = backend(SECRET_B)
        val error = assertFailsWith<SecureStorageException> { changed.getNow("app", "token") }
        assertEquals(SecureStorageError.KeyChanged, error.error)
        // The way out: delete, then store again under the new secret.
        assertTrue(changed.deleteNow("app", "token"))
        changed.setNow("app", "token", "v2".encodeToByteArray())
        assertEquals("v2", backend(SECRET_B).getNow("app", "token")?.decodeToString())
    }

    @Test
    fun aFileMovedToAnotherAccountDoesNotDecrypt() {
        val store = backend(SECRET_A)
        store.setNow("app", "a", "secret-of-a".encodeToByteArray())
        store.setNow("app", "b", "secret-of-b".encodeToByteArray())
        val a = root.resolve(sha256Hex("app")).resolve(sha256Hex("a"))
        val b = root.resolve(sha256Hex("app")).resolve(sha256Hex("b"))
        Files.copy(a, b, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        val error = assertFailsWith<SecureStorageException> { backend(SECRET_A).getNow("app", "b") }
        assertEquals(SecureStorageError.Corrupted, error.error)
    }

    @Test
    fun clearDeletesOneServiceOnlyWithoutTheKey() {
        backend(SECRET_A).setNow("app", "a", byteArrayOf(1))
        backend(SECRET_A).setNow("app", "b", byteArrayOf(2))
        backend(SECRET_A).setNow("other", "a", byteArrayOf(3))
        // Even with a changed portal secret: clearing is how an app recovers from KeyChanged.
        backend(SECRET_B).clearNow("app")
        assertNull(backend(SECRET_A).getNow("app", "a"))
        assertNull(backend(SECRET_A).getNow("app", "b"))
        assertEquals(3, backend(SECRET_A).getNow("other", "a")?.single()?.toInt())
        backend(SECRET_A).clearNow("app")
    }

    /** The specification: a token the portal returns must be passed back on the next call. */
    @Test
    fun theReturnedTokenIsKeptAndPassedBack() {
        val first = mutableListOf<String?>()
        backend(SECRET_A, returnedToken = "token-1", received = first).setNow("app", "x", byteArrayOf(1))
        assertEquals(listOf<String?>(null), first)
        assertEquals("token-1", root.resolve("portal-token").readText())

        val second = mutableListOf<String?>()
        backend(SECRET_A, received = second).getNow("app", "x")
        assertEquals(listOf<String?>("token-1"), second)
    }

    private companion object {
        val SECRET_A = ByteArray(64) { 1 }
        val SECRET_B = ByteArray(64) { 2 }
    }
}
