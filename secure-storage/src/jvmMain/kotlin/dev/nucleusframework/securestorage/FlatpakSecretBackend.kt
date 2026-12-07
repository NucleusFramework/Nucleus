package dev.nucleusframework.securestorage

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Secrets of a Flatpak app, where the Secret Service is out of reach (Flathub does not grant
 * `--talk-name=org.freedesktop.secrets`): the Secret portal hands the app a secret of its own,
 * kept by the desktop's keyring, and each secret is a file ([EncryptedFileBackend]) sealed as a
 * [SealedBox] with a key derived from it (HKDF-SHA256, as Chromium does). This is libsecret's own
 * scheme for sandboxed apps. Files live in `$XDG_DATA_HOME/nucleus-secure-storage`.
 *
 * The portal secret is meant to be stable, but it changes when the user switches keyring backend
 * or wipes their keyring, and KWallet 6.2.0 made a new one on every call (KDE bug 487348): every
 * file then fails with [SecureStorageError.KeyChanged], which [delete] clears. The `token` the
 * portal may return is kept next to the files and passed back, as its specification requires.
 *
 * @param secretSource asks the portal; the tests stand in for it
 */
internal class FlatpakSecretBackend(
    private val root: Path = defaultRoot(),
    private val secretSource: (token: String?) -> NativeSecureStorageBridge.PortalAnswer = { token ->
        NativeSecureStorageBridge.portalSecret(DesktopStoreCalls.timeoutMillis.portalBound(), token)
    },
) : EncryptedFileBackend() {
    /** Read and written inside [DesktopStoreCalls] only, one call at a time. */
    private var key: ByteArray? = null

    override val backend: SecureStorageBackend
        get() =
            if (NativeSecureStorageBridge.isLoaded) {
                SecureStorageBackend.FlatpakSecretPortal
            } else {
                SecureStorageBackend.None
            }

    override fun root(): Path = root

    override fun seal(
        plaintext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray = SealedBox.seal(key(), plaintext, associatedData)

    override fun open(
        sealed: ByteArray,
        associatedData: ByteArray,
    ): ByteArray = SealedBox.open(key(), sealed, associatedData)

    override fun probeNow() {
        key()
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
