package dev.nucleusframework.securestorage

import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions

/**
 * Secrets of a Flatpak app, where the Secret Service is out of reach (Flathub does not grant
 * `--talk-name=org.freedesktop.secrets`): the Secret portal hands the app a secret of its own,
 * kept by the desktop's keyring, and each secret is a file encrypted with a key derived from it
 * (HKDF-SHA256, as Chromium does). This is libsecret's own scheme for sandboxed apps.
 *
 * Layout: `$XDG_DATA_HOME/nucleus-secure-storage/<sha256(service)>/<sha256(account)>`, each file
 * a [SealedBox] with the service and account as associated data, so a file moved to another
 * name does not decrypt. Directories are `0700`, files `0600`, written atomically. Writes of
 * several processes need no lock: the last atomic rename wins, nothing is torn.
 *
 * The portal secret is meant to be stable, but it changes when the user switches keyring backend
 * or wipes their keyring, and KWallet 6.2.0 made a new one on every call (KDE bug 487348): every
 * file then fails with [SecureStorageError.KeyChanged], which [delete] clears. The `token` the
 * portal may return is kept next to the files and passed back, as its specification requires.
 *
 * File names are plain SHA-256 of the names: someone who can list the sandbox's data directory
 * (only this user can) may confirm that a guessed account exists, never its secret. Keyed names
 * would hide that but make [clear] and recovery from a changed portal secret need the key.
 *
 * @param secretSource asks the portal; the tests stand in for it
 */
internal class FlatpakSecretBackend(
    private val root: Path = defaultRoot(),
    private val secretSource: (token: String?) -> NativeSecureStorageBridge.PortalAnswer = { token ->
        NativeSecureStorageBridge.portalSecret(DesktopStoreCalls.timeoutMillis.portalBound(), token)
    },
) : SecretBackend {
    /** Read and written inside [DesktopStoreCalls] only, one call at a time. */
    private var key: ByteArray? = null

    override val backend: SecureStorageBackend
        get() =
            if (NativeSecureStorageBridge.isLoaded) {
                SecureStorageBackend.FlatpakSecretPortal
            } else {
                SecureStorageBackend.None
            }

    override suspend fun probe(options: SecretStoreOptions) {
        DesktopStoreCalls.run { files { key() } }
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
    ): Unit = files { write(file(service, account), SealedBox.seal(key(), secret, associatedData(service, account))) }

    internal fun getNow(
        service: String,
        account: String,
    ): ByteArray? =
        files {
            val file = file(service, account)
            if (Files.exists(file)) {
                SealedBox.open(key(), Files.readAllBytes(file), associatedData(service, account))
            } else {
                null
            }
        }

    internal fun deleteNow(
        service: String,
        account: String,
    ): Boolean = files { Files.deleteIfExists(file(service, account)) }

    /** Deletes the directory of [service]: every secret of it, SafeStorage keys included. No key needed. */
    internal fun clearNow(service: String): Unit =
        files {
            val directory = root.resolve(sha256Hex(service))
            if (Files.isDirectory(directory)) {
                Files.newDirectoryStream(directory).use { entries -> entries.forEach(Files::deleteIfExists) }
                Files.deleteIfExists(directory)
            }
        }

    private fun key(): ByteArray =
        key ?: run {
            val tokenFile = root.resolve(TOKEN_FILE)
            val token = if (Files.exists(tokenFile)) Files.readString(tokenFile).trim().ifEmpty { null } else null
            val answer = secretSource(token)
            if (answer.token != null &&
                answer.token != token
            ) {
                write(tokenFile, answer.token.toByteArray(Charsets.UTF_8))
            }
            try {
                hkdfSha256(answer.secret, KEY_INFO.toByteArray(Charsets.UTF_8)).also { key = it }
            } finally {
                answer.secret.fill(0)
            }
        }

    private fun file(
        service: String,
        account: String,
    ): Path = root.resolve(sha256Hex(service)).resolve(sha256Hex(account))

    private fun associatedData(
        service: String,
        account: String,
    ): ByteArray = "$service\u0000$account".toByteArray(Charsets.UTF_8)

    private fun write(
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
            val ownerOnly = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
            Files.createDirectory(directory, ownerOnly)
        } catch (_: FileAlreadyExistsException) {
            // Created by another process in between.
        }
    }

    private inline fun <T> files(block: () -> T): T =
        try {
            block()
        } catch (e: IOException) {
            throw SecureStorageException(SecureStorageError.Platform, "Secret file: ${e.message}", e)
        }

    companion object {
        /** The backend of the running Flatpak. */
        val instance: FlatpakSecretBackend by lazy { FlatpakSecretBackend() }

        /** Binds the derived key to its purpose and algorithm (RFC 5869 §3.2). */
        private const val KEY_INFO = "dev.nucleusframework.secure-storage/flatpak/v1/aes-256-gcm"
        private const val TOKEN_FILE = "portal-token"

        /** A few seconds past the call runner's own bound, so the runner reports the timeout. */
        private const val PORTAL_TIMEOUT_MARGIN_MILLIS = 5_000L

        private fun Long.portalBound(): Long = if (this == Long.MAX_VALUE) this else this + PORTAL_TIMEOUT_MARGIN_MILLIS

        private fun defaultRoot(): Path {
            val dataHome =
                System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotEmpty() }
                    ?: Paths.get(System.getProperty("user.home"), ".local", "share").toString()
            return Paths.get(dataHome, "nucleus-secure-storage")
        }
    }
}
