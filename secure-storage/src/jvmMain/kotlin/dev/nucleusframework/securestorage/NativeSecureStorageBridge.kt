package dev.nucleusframework.securestorage

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.graalvm.annotations.NativeImageAccess

private const val LIBRARY_NAME = "nucleus_secure_storage"

/** Returned by `nativeGet` / `nativeDelete` when nothing matches. */
private const val NOT_FOUND = -1

/** Where the accessibility (ordinal + 1) sits in the flags. */
private const val ACCESSIBILITY_SHIFT = 8

/**
 * JNI surface of `nucleus_secure_storage`. Every call blocks (D-Bus, keychain prompts): callers
 * run it on [desktopStoreDispatcher]. Codes are `SecureStorageError` ordinals + 1, `0` is success.
 * One Kotlin wrapper per `external` entry point, hence the function count.
 */
@Suppress("TooManyFunctions")
@NativeImageAccess(jni = true)
internal object NativeSecureStorageBridge {
    private val loaded = NativeLibraryLoader.load(LIBRARY_NAME, NativeSecureStorageBridge::class.java)

    val isLoaded: Boolean
        get() = loaded

    fun probe(options: SecretStoreOptions) {
        val message = arrayOfNulls<String>(1)
        check(nativeProbe(flags(options), message), message)
    }

    fun set(
        service: String,
        account: String,
        secret: ByteArray,
        options: SecretStoreOptions,
    ) {
        val message = arrayOfNulls<String>(1)
        check(nativeSet(service, account, secret, flags(options), message), message)
    }

    fun get(
        service: String,
        account: String,
        options: SecretStoreOptions,
    ): ByteArray? {
        val out = arrayOfNulls<ByteArray>(1)
        val message = arrayOfNulls<String>(1)
        val code = nativeGet(service, account, flags(options), out, message)
        if (code == NOT_FOUND) return null
        check(code, message)
        return out[0] ?: throw SecureStorageException(SecureStorageError.Platform, "No secret returned")
    }

    fun delete(
        service: String,
        account: String,
        options: SecretStoreOptions,
    ): Boolean {
        val message = arrayOfNulls<String>(1)
        val code = nativeDelete(service, account, flags(options), message)
        if (code == NOT_FOUND) return false
        check(code, message)
        return true
    }

    /** Deletes every credential of [service]; returns how many. */
    fun clear(
        service: String,
        options: SecretStoreOptions,
    ): Int {
        val out = IntArray(1)
        val message = arrayOfNulls<String>(1)
        check(nativeClear(service, flags(options), out, message), message)
        return out[0]
    }

    /**
     * The app's secret from the Flatpak Secret portal (Linux only), waiting at most [timeoutMillis]
     * for it. [token] is the one the previous answer carried, if any; the answer carries the next.
     */
    fun portalSecret(
        timeoutMillis: Long,
        token: String?,
    ): PortalAnswer {
        val out = arrayOfNulls<ByteArray>(1)
        val outToken = arrayOfNulls<String>(1)
        val message = arrayOfNulls<String>(1)
        check(nativePortalSecret(timeoutMillis, token, out, outToken, message), message)
        val secret = out[0] ?: throw SecureStorageException(SecureStorageError.Platform, "No secret returned")
        return PortalAnswer(secret, outToken[0])
    }

    /**
     * The package family name of this process (Windows only).
     *
     * @throws SecureStorageException [SecureStorageError.AccessDenied] without package identity
     */
    fun packageFamilyName(): String {
        val out = arrayOfNulls<String>(1)
        val message = arrayOfNulls<String>(1)
        check(nativePackageFamilyName(out, message), message)
        return out[0] ?: throw SecureStorageException(SecureStorageError.Platform, "No package family name returned")
    }

    /** Seals ([seal]) or opens [data] with the user's DPAPI key, bound to [entropy] (Windows only). */
    fun dpapi(
        seal: Boolean,
        data: ByteArray,
        entropy: ByteArray,
    ): ByteArray {
        val out = arrayOfNulls<ByteArray>(1)
        val message = arrayOfNulls<String>(1)
        check(nativeDpapi(seal, data, entropy, out, message), message)
        return out[0] ?: throw SecureStorageException(SecureStorageError.Platform, "No DPAPI result returned")
    }

    /** Drops the cached store connection: the next call opens a new one. */
    fun reset() {
        nativeReset()
    }

    /** What the Secret portal answered. */
    class PortalAnswer(
        val secret: ByteArray,
        val token: String?,
    )

    /** Bit 0: macOS Data Protection keychain. Bits 8..15: accessibility ordinal + 1. */
    internal fun flags(options: SecretStoreOptions): Int =
        (if (options.macOsDataProtectionKeychain) 1 else 0) or
            ((options.accessibility.ordinal + 1) shl ACCESSIBILITY_SHIFT)

    private fun check(
        code: Int,
        message: Array<String?>,
    ) {
        if (code == 0) return
        val error = SecureStorageError.entries.getOrElse(code - 1) { SecureStorageError.Platform }
        throw SecureStorageException(error, message[0])
    }

    @JvmStatic
    private external fun nativeProbe(
        flags: Int,
        message: Array<String?>,
    ): Int

    @JvmStatic
    private external fun nativeSet(
        service: String,
        account: String,
        secret: ByteArray,
        flags: Int,
        message: Array<String?>,
    ): Int

    @JvmStatic
    private external fun nativeGet(
        service: String,
        account: String,
        flags: Int,
        out: Array<ByteArray?>,
        message: Array<String?>,
    ): Int

    @JvmStatic
    private external fun nativeDelete(
        service: String,
        account: String,
        flags: Int,
        message: Array<String?>,
    ): Int

    @JvmStatic
    private external fun nativeClear(
        service: String,
        flags: Int,
        out: IntArray,
        message: Array<String?>,
    ): Int

    @JvmStatic
    private external fun nativeReset()

    @JvmStatic
    private external fun nativePackageFamilyName(
        out: Array<String?>,
        message: Array<String?>,
    ): Int

    @JvmStatic
    private external fun nativeDpapi(
        seal: Boolean,
        data: ByteArray,
        entropy: ByteArray,
        out: Array<ByteArray?>,
        message: Array<String?>,
    ): Int

    @JvmStatic
    private external fun nativePortalSecret(
        timeoutMillis: Long,
        token: String?,
        out: Array<ByteArray?>,
        outToken: Array<String?>,
        message: Array<String?>,
    ): Int
}
