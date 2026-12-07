package dev.nucleusframework.securestorage

import dev.nucleusframework.core.runtime.Platform
import java.nio.file.Path
import java.nio.file.Paths

internal actual fun platformSafeStorageCipher(
    service: String,
    keyName: String,
    options: SecretStoreOptions,
): SafeStorageCipher = StoredKeySafeStorageCipher(SecretStore(service, options), keyName)

internal actual suspend fun <T> withKeyCreationLock(
    name: String,
    block: suspend () -> T,
): T = ProcessFileLock.withLock(desktopLockDirectory, name, block)

/**
 * Per-user, so processes of the same user meet on the same file whatever their working
 * directory: `$XDG_CACHE_HOME` (inside a Flatpak, the sandbox's own), `~/Library/Caches` on
 * macOS (the container's inside the App Sandbox), `%LOCALAPPDATA%` on Windows.
 */
private val desktopLockDirectory: Path by lazy {
    val home = System.getProperty("user.home")
    val base =
        when (Platform.Current) {
            Platform.Windows ->
                System.getenv("LOCALAPPDATA")?.takeIf { it.isNotEmpty() }
                    ?: Paths.get(home, "AppData", "Local").toString()
            Platform.MacOS -> Paths.get(home, "Library", "Caches").toString()
            else -> System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotEmpty() } ?: Paths.get(home, ".cache").toString()
        }
    Paths.get(base, "nucleus-secure-storage", "locks")
}
