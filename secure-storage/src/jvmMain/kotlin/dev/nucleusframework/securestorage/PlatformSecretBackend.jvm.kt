package dev.nucleusframework.securestorage

import dev.nucleusframework.core.runtime.ExecutableRuntime
import dev.nucleusframework.core.runtime.Platform

internal actual val platformSecretBackend: SecretBackend by lazy {
    when {
        Platform.Current == Platform.Linux && ExecutableRuntime.isFlatpak() -> FlatpakSecretBackend.instance
        Platform.Current == Platform.Windows -> WindowsSecretBackend
        else -> KeyringSecretBackend
    }
}

/** keyring-rs's store of the OS, through `nucleus_secure_storage`. */
internal object KeyringSecretBackend : SecretBackend {
    override val backend: SecureStorageBackend
        get() = backendFor(SecretStoreOptions())

    override fun backendFor(options: SecretStoreOptions): SecureStorageBackend =
        when {
            !NativeSecureStorageBridge.isLoaded -> SecureStorageBackend.None
            Platform.Current == Platform.MacOS ->
                if (options.macOsDataProtectionKeychain) {
                    SecureStorageBackend.DataProtectionKeychain
                } else {
                    SecureStorageBackend.MacOsKeychain
                }
            Platform.Current == Platform.Windows -> SecureStorageBackend.WindowsCredentialManager
            Platform.Current == Platform.Linux -> SecureStorageBackend.SecretService
            else -> SecureStorageBackend.None
        }

    override suspend fun probe(options: SecretStoreOptions) =
        DesktopStoreCalls.run {
            NativeSecureStorageBridge.probe(options)
        }

    override suspend fun set(
        service: String,
        account: String,
        secret: ByteArray,
        options: SecretStoreOptions,
    ) = DesktopStoreCalls.run { NativeSecureStorageBridge.set(service, account, secret, options) }

    override suspend fun get(
        service: String,
        account: String,
        options: SecretStoreOptions,
    ): ByteArray? = DesktopStoreCalls.run { NativeSecureStorageBridge.get(service, account, options) }

    override suspend fun delete(
        service: String,
        account: String,
        options: SecretStoreOptions,
    ): Boolean = DesktopStoreCalls.run { NativeSecureStorageBridge.delete(service, account, options) }

    /** Every credential whose service is [service]: Secret Service items in any collection,
     * keychain generic passwords, Credential Manager targets `<account>@<service>`. */
    override suspend fun clear(
        service: String,
        options: SecretStoreOptions,
    ) {
        DesktopStoreCalls.run { NativeSecureStorageBridge.clear(service, options) }
    }
}
