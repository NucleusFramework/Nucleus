package dev.nucleusframework.securestorage

import dev.whyoleg.cryptography.BinarySize.Companion.bytes
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.AES
import dev.whyoleg.cryptography.algorithms.HKDF
import dev.whyoleg.cryptography.algorithms.HMAC
import dev.whyoleg.cryptography.algorithms.SHA256
import dev.whyoleg.cryptography.random.CryptographyRandom
import kotlin.coroutines.cancellation.CancellationException

/**
 * AES-256-GCM through cryptography-kotlin (the JDK's JCA on desktop, CryptoKit on iOS), for every
 * cipher that holds its key in process: SafeStorage on desktop and iOS, the Flatpak file store.
 *
 * Format: `[version 1][key id (8)][nonce (12)][ciphertext][tag (16)]`. The key id is the first
 * 8 bytes of HMAC-SHA256(key, "…/key-id/v1"): it reveals nothing about the key, and tells
 * "sealed with another key" ([SecureStorageError.KeyChanged]: the key was replaced, deleted and
 * recreated, or the Flatpak portal secret changed) apart from altered data
 * ([SecureStorageError.Corrupted]). It is read before the tag is checked, so it is a hint: only
 * the tag admits plaintext.
 *
 * The associated data is the fixed-size header followed by the caller's, so it parses one way
 * only (RFC 5116 §3.3). Random 96-bit nonces bound one key to 2^32 seals (NIST SP 800-38D §8.3):
 * documented on [SafeStorage], unreachable for a credential store. A future version byte can
 * move to per-message subkeys if that ever matters.
 */
internal object SealedBox {
    const val VERSION: Byte = 1
    const val KEY_SIZE = 32
    private const val KEY_ID_SIZE = 8
    private const val HEADER_SIZE = 1 + KEY_ID_SIZE
    private const val NONCE_SIZE = 12
    private const val TAG_SIZE = 16
    private val KEY_ID_LABEL = "dev.nucleusframework.secure-storage/key-id/v1".encodeToByteArray()

    private val aesGcm by lazy { CryptographyProvider.Default.get(AES.GCM) }

    fun seal(
        key: ByteArray,
        plaintext: ByteArray,
        associatedData: ByteArray = ByteArray(0),
    ): ByteArray {
        val header = byteArrayOf(VERSION) + keyId(key)
        // The cipher draws a random nonce and returns nonce + ciphertext + tag.
        val body = cipher(key).encryptBlocking(plaintext, header + associatedData)
        return header + body
    }

    /**
     * @throws SecureStorageException [SecureStorageError.KeyChanged] when [sealed] comes from
     * another key, [SecureStorageError.Corrupted] when it was altered or is not ours
     */
    fun open(
        key: ByteArray,
        sealed: ByteArray,
        associatedData: ByteArray = ByteArray(0),
    ): ByteArray {
        checkHeader(key, sealed)
        val header = sealed.copyOfRange(0, HEADER_SIZE)
        return try {
            cipher(key).decryptBlocking(sealed.copyOfRange(HEADER_SIZE, sealed.size), header + associatedData)
        } catch (e: CancellationException) {
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            // The providers report a failed tag with their own exception types (AEADBadTagException
            // on the JDK, a CryptoKit error on iOS).
            throw SecureStorageException(SecureStorageError.Corrupted, "The ciphertext was altered", e)
        }
    }

    /**
     * Refuses what is not a ciphertext of ours ([SecureStorageError.Corrupted]) or was not sealed
     * with [key] ([SecureStorageError.KeyChanged]).
     */
    private fun checkHeader(
        key: ByteArray,
        sealed: ByteArray,
    ) {
        val (error, problem) =
            when {
                sealed.size < HEADER_SIZE + NONCE_SIZE + TAG_SIZE ->
                    SecureStorageError.Corrupted to
                        "The ciphertext is too short"
                sealed[0] != VERSION -> SecureStorageError.Corrupted to "Unknown ciphertext version ${sealed[0]}"
                !sealed.copyOfRange(1, HEADER_SIZE).contentEquals(keyId(key)) ->
                    SecureStorageError.KeyChanged to
                        "This data was encrypted with another key: the key was replaced, or deleted and created again"
                else -> return
            }
        throw SecureStorageException(error, problem)
    }

    /** The first bytes of HMAC-SHA256(key, label): identifies the key without revealing it. */
    fun keyId(key: ByteArray): ByteArray =
        CryptographyProvider.Default
            .get(HMAC)
            .keyDecoder(SHA256)
            .decodeFromByteArrayBlocking(HMAC.Key.Format.RAW, key)
            .signatureGenerator()
            .generateSignatureBlocking(KEY_ID_LABEL)
            .copyOf(KEY_ID_SIZE)

    private fun cipher(key: ByteArray) =
        aesGcm
            .keyDecoder()
            .decodeFromByteArrayBlocking(AES.Key.Format.RAW, key)
            .cipher()
}

/** HKDF-SHA256 (RFC 5869) with no salt (a block of zeros), for [size] bytes. */
internal fun hkdfSha256(
    inputKeyMaterial: ByteArray,
    info: ByteArray,
    size: Int = SealedBox.KEY_SIZE,
): ByteArray =
    CryptographyProvider.Default
        .get(HKDF)
        .secretDerivation(SHA256, size.bytes, salt = null, info = info)
        .deriveSecretToByteArrayBlocking(inputKeyMaterial)

/** Lower-case hex SHA-256 of the UTF-8 bytes of [value]. */
internal fun sha256Hex(value: String): String =
    CryptographyProvider.Default
        .get(SHA256)
        .hasher()
        .hashBlocking(value.encodeToByteArray())
        .joinToString("") { byte -> (byte.toInt() and BYTE_MASK).toString(HEX_RADIX).padStart(2, '0') }

/** [size] bytes from the platform's cryptographically secure generator. */
internal fun secureRandomBytes(size: Int): ByteArray = CryptographyRandom.nextBytes(size)

private const val BYTE_MASK = 0xff
private const val HEX_RADIX = 16
