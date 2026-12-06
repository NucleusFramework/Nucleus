package dev.nucleusframework.securestorage

import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/**
 * A store of one file per secret, sealed by a platform-held key: the Flatpak store
 * ([FlatpakSecretBackend], keyed by the Secret portal) and the Windows package store
 * ([WindowsPackageSecretBackend], sealed with DPAPI).
 *
 * Layout: `<root>/<sha256(service)>/<sha256(account)>`. Each file is sealed with `service NUL
 * account` as associated data, so a file moved to another name does not open. Directories are
 * `0700` and files `0600` where the file system has POSIX permissions (elsewhere they inherit
 * the user-only ACL of their parent), written atomically by [AtomicSecretFile]. Writes of several
 * processes need no lock: the last atomic rename wins, nothing is torn.
 *
 * File names are plain SHA-256 of the names: someone who can list the directory (only this user
 * can) may confirm that a guessed account exists, never its secret. Keyed names would hide that
 * but make [clear] and recovery from a lost key need the key.
 *
 * Every call runs inside [DesktopStoreCalls], one at a time, so subclasses may cache without
 * synchronization.
 */
internal abstract class EncryptedFileBackend : SecretBackend {
    /** The directory of every service's files. May throw when the store cannot be used. */
    protected abstract fun root(): Path

    /** Seals [plaintext] bound to [associatedData]. */
    protected abstract fun seal(
        plaintext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray

    /** Opens what [seal] produced for the same [associatedData]. */
    protected abstract fun open(
        sealed: ByteArray,
        associatedData: ByteArray,
    ): ByteArray

    /** Checks that the store can seal and open, writing nothing it does not need. */
    protected abstract fun probeNow()

    override suspend fun probe(options: SecretStoreOptions) {
        DesktopStoreCalls.run { files { probeNow() } }
    }

    override suspend fun set(
        service: String,
        account: String,
        secret: ByteArray,
        options: SecretStoreOptions,
    ): Unit = DesktopStoreCalls.run { setNow(service, account, secret) }

    override suspend fun get(
        service: String,
        account: String,
        options: SecretStoreOptions,
    ): ByteArray? = DesktopStoreCalls.run { getNow(service, account) }

    override suspend fun delete(
        service: String,
        account: String,
        options: SecretStoreOptions,
    ): Boolean = DesktopStoreCalls.run { deleteNow(service, account) }

    override suspend fun clear(
        service: String,
        options: SecretStoreOptions,
    ): Unit = DesktopStoreCalls.run { clearNow(service) }

    /** [set] without the call runner, for the tests. */
    internal fun setNow(
        service: String,
        account: String,
        secret: ByteArray,
    ): Unit = files { write(file(service, account), seal(secret, associatedData(service, account))) }

    internal fun getNow(
        service: String,
        account: String,
    ): ByteArray? =
        files {
            val file = file(service, account)
            if (Files.exists(file)) open(Files.readAllBytes(file), associatedData(service, account)) else null
        }

    internal fun deleteNow(
        service: String,
        account: String,
    ): Boolean = files { Files.deleteIfExists(file(service, account)) }

    /** Deletes the directory of [service]: every secret of it, SafeStorage keys included. No key needed. */
    internal fun clearNow(service: String): Unit =
        files {
            val directory = root().resolve(sha256Hex(service))
            if (Files.isDirectory(directory)) {
                Files.newDirectoryStream(directory).use { entries -> entries.forEach(Files::deleteIfExists) }
                Files.deleteIfExists(directory)
            }
        }

    private fun file(
        service: String,
        account: String,
    ): Path = root().resolve(sha256Hex(service)).resolve(sha256Hex(account))

    private fun associatedData(
        service: String,
        account: String,
    ): ByteArray = "$service\u0000$account".toByteArray(Charsets.UTF_8)

    /** Writes [content] to [file] atomically, creating its private directories. */
    protected fun write(
        file: Path,
        content: ByteArray,
    ) {
        createPrivateDirectories(file.parent)
        AtomicSecretFile.write(file.toFile(), content, ownerOnly = true)
    }

    private fun createPrivateDirectories(directory: Path) {
        if (Files.isDirectory(directory)) return
        directory.parent?.let(::createPrivateDirectories)
        try {
            if (posix) {
                val ownerOnly = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
                Files.createDirectory(directory, ownerOnly)
            } else {
                Files.createDirectory(directory)
            }
        } catch (_: FileAlreadyExistsException) {
            // Created by another process in between.
        }
    }

    protected inline fun <T> files(block: () -> T): T =
        try {
            block()
        } catch (e: IOException) {
            throw SecureStorageException(SecureStorageError.Platform, "Secret file: ${e.message}", e)
        }

    private companion object {
        val posix: Boolean = "posix" in FileSystems.getDefault().supportedFileAttributeViews()
    }
}
