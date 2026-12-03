package dev.nucleusframework.securestorage

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** [SealedBox] through cryptography-kotlin's JDK provider. */
class SealedBoxTest {
    private val key = ByteArray(SealedBox.KEY_SIZE) { it.toByte() }

    @Test
    fun roundTrips() {
        val plaintext = "secret ✓".encodeToByteArray()
        val sealed = SealedBox.seal(key, plaintext, "aad".encodeToByteArray())
        assertEquals(SealedBox.VERSION, sealed[0])
        // version + key id + nonce + ciphertext + tag
        assertEquals(1 + 8 + 12 + plaintext.size + 16, sealed.size)
        assertContentEquals(plaintext, SealedBox.open(key, sealed, "aad".encodeToByteArray()))
    }

    @Test
    fun emptyAndLargePlaintextsRoundTrip() {
        assertContentEquals(ByteArray(0), SealedBox.open(key, SealedBox.seal(key, ByteArray(0))))
        val large = ByteArray(1_000_000) { (it * 31).toByte() }
        assertContentEquals(large, SealedBox.open(key, SealedBox.seal(key, large)))
    }

    @Test
    fun noncesDiffer() {
        val plaintext = ByteArray(8)
        assertFalse(SealedBox.seal(key, plaintext).contentEquals(SealedBox.seal(key, plaintext)))
    }

    @Test
    fun tamperingIsCorrupted() {
        val sealed = SealedBox.seal(key, ByteArray(8))
        sealed[sealed.size - 1] = (sealed[sealed.size - 1].toInt() xor 1).toByte()
        assertEquals(
            SecureStorageError.Corrupted,
            assertFailsWith<SecureStorageException> {
                SealedBox.open(key, sealed)
            }.error,
        )
    }

    @Test
    fun otherAssociatedDataIsCorrupted() {
        val sealed = SealedBox.seal(key, ByteArray(8), "a".encodeToByteArray())
        val error = assertFailsWith<SecureStorageException> { SealedBox.open(key, sealed, "b".encodeToByteArray()) }
        assertEquals(SecureStorageError.Corrupted, error.error)
    }

    @Test
    fun anotherKeyIsKeyChangedNotCorrupted() {
        val sealed = SealedBox.seal(key, ByteArray(8))
        val error = assertFailsWith<SecureStorageException> { SealedBox.open(ByteArray(SealedBox.KEY_SIZE), sealed) }
        assertEquals(SecureStorageError.KeyChanged, error.error)
    }

    @Test
    fun aForgedKeyIdIsStillRefused() {
        // Same key id bytes as the real key, but the tag cannot verify under another key.
        val other = ByteArray(SealedBox.KEY_SIZE) { 7 }
        val sealed = SealedBox.seal(other, ByteArray(8))
        SealedBox.keyId(key).copyInto(sealed, destinationOffset = 1)
        assertEquals(
            SecureStorageError.Corrupted,
            assertFailsWith<SecureStorageException> {
                SealedBox.open(key, sealed)
            }.error,
        )
    }

    @Test
    fun truncatedOrUnknownVersionIsCorrupted() {
        assertEquals(
            SecureStorageError.Corrupted,
            assertFailsWith<SecureStorageException> {
                SealedBox.open(key, ByteArray(10))
            }.error,
        )
        val sealed = SealedBox.seal(key, ByteArray(8)).also { it[0] = 9 }
        assertEquals(
            SecureStorageError.Corrupted,
            assertFailsWith<SecureStorageException> {
                SealedBox.open(key, sealed)
            }.error,
        )
    }

    /** RFC 5869, test case 3 (no salt, no info), first 32 bytes of the output. */
    @Test
    fun hkdfMatchesRfc5869() {
        val okm = hkdfSha256(ByteArray(22) { 0x0b }, ByteArray(0))
        assertEquals(
            "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d",
            okm.joinToString("") { "%02x".format(it) },
        )
    }

    @Test
    fun sha256HexMatchesAKnownDigest() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", sha256Hex("abc"))
    }
}
