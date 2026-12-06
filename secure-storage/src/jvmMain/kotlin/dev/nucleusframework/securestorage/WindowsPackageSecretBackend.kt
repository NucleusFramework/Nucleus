package dev.nucleusframework.securestorage

import java.nio.file.Path
import java.nio.file.Paths

/**
 * The store of a packaged Windows app (MSIX / AppX), opted in with
 * [SecretStoreOptions.windowsPackageStore]: each secret is a file ([EncryptedFileBackend]) in the
 * package's own `LocalState`, sealed with DPAPI (`CryptProtectData`, user scope) bound to its
 * service and account.
 *
 * What the package brings over the Credential Manager: the secrets belong to the package (Windows
 * deletes `LocalState` when the app is uninstalled, where credentials outlive it), no other app
 * shares their namespace, no 2560-byte limit, and nothing shows in the Credential Manager. What it
 * does not bring: an OS-enforced boundary. A full-trust app runs as the user, and any process of
 * that user can read the package's files and call DPAPI, exactly as it can read every Credential
 * Manager entry. The Credential Locker (`PasswordVault`) is no better: measured, its entries
 * written by a packaged full-trust app are read by an unpackaged process and by another package.
 *
 * Format: `[1][DPAPI blob]`; the entropy is `KEY_INFO NUL service NUL account`. Without package
 * identity every call fails with [SecureStorageError.AccessDenied].
 *
 * @param localAppData the user's `%LOCALAPPDATA%`, where Windows keeps `Packages\<family name>`
 * @param familyName the package family name of this process; the tests stand in for it
 */
internal class WindowsPackageSecretBackend(
    private val localAppData: Path = defaultLocalAppData(),
    private val familyName: () -> String = NativeSecureStorageBridge::packageFamilyName,
) : EncryptedFileBackend() {
    /** Read and written inside [DesktopStoreCalls] only. A process never changes package. */
    private var root: Path? = null

    override val backend: SecureStorageBackend
        get() =
            if (NativeSecureStorageBridge.isLoaded) {
                SecureStorageBackend.WindowsPackageStore
            } else {
                SecureStorageBackend.None
            }

    override fun root(): Path =
        root ?: localAppData
            .resolve("Packages")
            .resolve(familyName())
            .resolve("LocalState")
            .resolve(DIRECTORY)
            .also { root = it }

    override fun seal(
        plaintext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray {
        val blob = NativeSecureStorageBridge.dpapi(seal = true, plaintext, entropy(associatedData))
        return byteArrayOf(VERSION) + blob
    }

    override fun open(
        sealed: ByteArray,
        associatedData: ByteArray,
    ): ByteArray {
        if (sealed.isEmpty() || sealed[0] != VERSION) {
            throw SecureStorageException(SecureStorageError.Corrupted, "Not a secret file of this store")
        }
        return NativeSecureStorageBridge.dpapi(
            seal = false,
            sealed.copyOfRange(1, sealed.size),
            entropy(associatedData),
        )
    }

    /** Package identity, then a DPAPI round trip in memory. */
    override fun probeNow() {
        root()
        val probe = byteArrayOf(1)
        open(seal(probe, PROBE_DATA), PROBE_DATA).fill(0)
    }

    private fun entropy(associatedData: ByteArray): ByteArray = KEY_INFO_BYTES + 0 + associatedData

    companion object {
        /** The backend of the running package. */
        val instance: WindowsPackageSecretBackend by lazy { WindowsPackageSecretBackend() }

        private const val VERSION: Byte = 1
        private const val DIRECTORY = "nucleus-secure-storage"

        /** Binds every blob to this store and format version. */
        private const val KEY_INFO = "dev.nucleusframework.secure-storage/windows-package/v1"
        private val KEY_INFO_BYTES = KEY_INFO.toByteArray(Charsets.UTF_8)
        private val PROBE_DATA = "probe".toByteArray(Charsets.UTF_8)

        private fun defaultLocalAppData(): Path =
            System.getenv("LOCALAPPDATA")?.takeIf { it.isNotEmpty() }?.let { Paths.get(it) }
                ?: Paths.get(System.getProperty("user.home"), "AppData", "Local")
    }
}

/**
 * Windows: the Credential Manager, or the package store when the options opt in to it
 * ([SecretStoreOptions.windowsPackageStore]).
 */
internal object WindowsSecretBackend : SecretBackend {
    private fun of(options: SecretStoreOptions): SecretBackend =
        if (options.windowsPackageStore) WindowsPackageSecretBackend.instance else KeyringSecretBackend

    override val backend: SecureStorageBackend
        get() = KeyringSecretBackend.backend

    override fun backendFor(options: SecretStoreOptions): SecureStorageBackend = of(options).backendFor(options)

    override suspend fun probe(options: SecretStoreOptions) = of(options).probe(options)

    override suspend fun set(
        service: String,
        account: String,
        secret: ByteArray,
        options: SecretStoreOptions,
    ) = of(options).set(service, account, secret, options)

    override suspend fun get(
        service: String,
        account: String,
        options: SecretStoreOptions,
    ): ByteArray? = of(options).get(service, account, options)

    override suspend fun delete(
        service: String,
        account: String,
        options: SecretStoreOptions,
    ): Boolean = of(options).delete(service, account, options)

    override suspend fun clear(
        service: String,
        options: SecretStoreOptions,
    ) = of(options).clear(service, options)
}
