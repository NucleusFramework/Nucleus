package dev.nucleusframework.securestorage

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.io.IOException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-256-GCM with non-exportable Android Keystore keys (cryptography-kotlin cannot use those, so
 * this one goes through the platform's `Cipher`). The Keystore picks the nonce.
 *
 * Format: `[version 1][accessibility ordinal][key stamp (8)][nonce (12)][ciphertext + tag (16)]`;
 * the header is authenticated with the caller's associated data. The accessibility byte names
 * the key that sealed it, so a secret stays readable after its store's options change; the key
 * stamp is the key's Keystore creation time, so data sealed by a key that was since lost and
 * created again fails with [SecureStorageError.KeyChanged] instead of looking corrupted.
 *
 * Keys are created under [ProcessFileLock]: two processes of the app generating the same alias at
 * once would each seal with their own key, the second replacing the first in the Keystore.
 */
internal object AndroidKeystoreAes {
    private const val PROVIDER = "AndroidKeyStore"
    private const val VERSION: Byte = 1
    private const val STAMP_SIZE = 8
    private const val NONCE_SIZE = 12
    private const val TAG_BITS = 128
    private const val TAG_SIZE = TAG_BITS / Byte.SIZE_BITS
    private const val AUTHENTICATED_HEADER_SIZE = 2 + STAMP_SIZE
    private const val HEADER_SIZE = AUTHENTICATED_HEADER_SIZE + NONCE_SIZE
    private const val KEY_BITS = 256

    private val keyStore: KeyStore by lazy { KeyStore.getInstance(PROVIDER).apply { load(null) } }

    fun seal(
        alias: String,
        accessibility: SecretAccessibility,
        plaintext: ByteArray,
        associatedData: ByteArray,
    ): ByteArray =
        guard {
            val key = key(alias, accessibility, create = true) ?: error("Keystore key $alias was not created")
            val header =
                ByteBuffer
                    .allocate(AUTHENTICATED_HEADER_SIZE)
                    .put(VERSION)
                    .put(accessibility.ordinal.toByte())
                    .putLong(stamp(alias))
                    .array()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(header)
            cipher.updateAAD(associatedData)
            val body = cipher.doFinal(plaintext)
            val nonce = cipher.iv
            check(nonce.size == NONCE_SIZE) { "Unexpected GCM nonce size ${nonce.size}" }
            header + nonce + body
        }

    /** Opens what [seal] returned; [aliasOf] names the key from the accessibility the data was sealed with. */
    fun open(
        aliasOf: (SecretAccessibility) -> String,
        sealed: ByteArray,
        associatedData: ByteArray,
    ): ByteArray =
        guard {
            val accessibility = checkHeader(sealed)
            val alias = aliasOf(accessibility)
            val key = key(alias, accessibility, create = false)
            val sealedStamp = ByteBuffer.wrap(sealed, 2, STAMP_SIZE).long
            val stamp = if (key != null) stamp(alias) else 0L
            if (key == null || (stamp != 0L && sealedStamp != 0L && stamp != sealedStamp)) {
                throw SecureStorageException(
                    SecureStorageError.KeyChanged,
                    "The Keystore key that sealed this data is gone: lock screen removed, app data restored " +
                        "on another device, or the key was deleted",
                )
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                key,
                GCMParameterSpec(TAG_BITS, sealed, AUTHENTICATED_HEADER_SIZE, NONCE_SIZE),
            )
            cipher.updateAAD(sealed, 0, AUTHENTICATED_HEADER_SIZE)
            cipher.updateAAD(associatedData)
            cipher.doFinal(sealed, HEADER_SIZE, sealed.size - HEADER_SIZE)
        }

    /** Deletes every key whose alias starts with [prefix]; returns how many. */
    fun deleteKeysStartingWith(prefix: String): Int =
        guard {
            keyStore.aliases().toList().filter { it.startsWith(prefix) }.count { alias ->
                ProcessFileLock.withLockBlocking(androidLockDirectory(), alias) {
                    keyStore.containsAlias(alias).also { present -> if (present) keyStore.deleteEntry(alias) }
                }
            }
        }

    fun probe() {
        guard { keyStore.size() }
    }

    /** The accessibility the data was sealed with, after checking the header. */
    private fun checkHeader(sealed: ByteArray): SecretAccessibility {
        val problem =
            when {
                sealed.size < HEADER_SIZE + TAG_SIZE -> "The ciphertext is too short"
                sealed[0] != VERSION -> "Unknown ciphertext version ${sealed[0]}"
                else -> null
            }
        if (problem != null) throw corrupted(problem)
        return SecretAccessibility.entries.getOrNull(sealed[1].toInt())
            ?: throw corrupted("Unknown accessibility ${sealed[1]}")
    }

    /** The key's creation time in the Keystore, `0` when the Keystore does not tell. */
    private fun stamp(alias: String): Long = keyStore.getCreationDate(alias)?.time ?: 0L

    private fun key(
        alias: String,
        accessibility: SecretAccessibility,
        create: Boolean,
    ): SecretKey? {
        existing(alias)?.let { return it }
        if (!create) return null
        return ProcessFileLock.withLockBlocking(androidLockDirectory(), alias) {
            // Another process (or thread) may have created it while we waited for the lock.
            existing(alias) ?: generate(alias, accessibility)
        }
    }

    private fun existing(alias: String): SecretKey? = keyStore.getKey(alias, null) as? SecretKey

    private fun generate(
        alias: String,
        accessibility: SecretAccessibility,
    ): SecretKey {
        val spec =
            KeyGenParameterSpec
                .Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_BITS)
        val whenUnlocked =
            accessibility == SecretAccessibility.WhenUnlocked ||
                accessibility == SecretAccessibility.WhenUnlockedThisDeviceOnly
        // Not before Android 15: on 12 to 14 such keys cannot be created without a secure lock
        // screen, are deleted when it is removed, and refuse face unlock (KeyGenParameterSpec
        // documentation); some OEM builds refuse them while unlocked (dashpay/dash-wallet#1565).
        if (whenUnlocked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            spec.setUnlockedDeviceRequired(true)
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(spec.build())
        return generator.generateKey()
    }

    private inline fun <T> guard(block: () -> T): T =
        try {
            block()
        } catch (e: SecureStorageException) {
            throw e
        } catch (e: AEADBadTagException) {
            throw SecureStorageException(SecureStorageError.Corrupted, "The ciphertext was altered", e)
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw SecureStorageException(SecureStorageError.KeyChanged, "The Keystore invalidated the key for good", e)
        } catch (e: InvalidKeyException) {
            // Includes UserNotAuthenticatedException: a WhenUnlocked key while the device is locked.
            throw SecureStorageException(SecureStorageError.Unavailable, e.message, e)
        } catch (e: GeneralSecurityException) {
            throw keystoreFailure(e)
        } catch (e: ProviderException) {
            // Keystore2 failures (android.security.KeyStoreException) surface as this RuntimeException,
            // generating a WhenUnlocked key while locked (keystore2's DEVICE_LOCKED) included.
            throw keystoreFailure(e)
        } catch (e: IOException) {
            throw SecureStorageException(SecureStorageError.Platform, e.message, e)
        }
}

/**
 * A Keystore failure while the device is locked is the lock, not a fault: keystore2 refuses
 * WhenUnlocked keys with DEVICE_LOCKED, which reaches the app as several exception types.
 */
private fun keystoreFailure(e: Exception): SecureStorageException =
    if (deviceLocked()) {
        SecureStorageException(SecureStorageError.Unavailable, "The device is locked: ${e.message}", e)
    } else {
        SecureStorageException(SecureStorageError.Platform, e.message, e)
    }

private fun deviceLocked(): Boolean =
    (AndroidSecureStorageContext.application?.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)
        ?.isDeviceLocked == true
