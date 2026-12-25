// The lengths of ISO 32000-2, 7.6.4.
@file:Suppress("MagicNumber")

package dev.nucleusframework.document.internal.crypto

import dev.nucleusframework.document.PdfEncryption
import dev.nucleusframework.document.internal.Bytes

/**
 * The standard security handler, revision 6 (ISO 32000-2, 7.6.4): AES-256 with a random key,
 * itself encrypted under each password. Older revisions are broken and not offered.
 */
internal class StandardSecurity(
    encryption: PdfEncryption,
    private val random: (Int) -> ByteArray = ::secureRandomBytes,
) {
    private val fileKey = random(32)
    private val cipher = Aes(fileKey)

    /** The `/Encrypt` dictionary. */
    val dictionary: Bytes

    init {
        val permissions = encryption.permissions.fold(ALWAYS) { bits, p -> bits or (1 shl (p.bit - 1)) }
        val (user, userKey) = secret(password(encryption.userPassword), ByteArray(0))
        val (owner, ownerKey) = secret(password(encryption.ownerPassword), user)
        dictionary = Bytes().ascii("<</Filter/Standard/V 5/R 6/Length 256/P ").int(permissions)
        dictionary.ascii("/CF<</StdCF<</AuthEvent/DocOpen/CFM/AESV3/Length 32>>>>/StmF/StdCF/StrF/StdCF")
        entry("/U", user)
        entry("/UE", userKey)
        entry("/O", owner)
        entry("/OE", ownerKey)
        entry("/Perms", sealedPermissions(permissions))
        dictionary.ascii(">>")
    }

    fun encrypt(
        data: ByteArray,
        size: Int,
    ): ByteArray = cipher.seal(data, size, random(16))

    private fun entry(
        name: String,
        value: ByteArray,
    ) {
        dictionary.ascii(name).ascii("<")
        for (b in value) dictionary.hex(b.toInt() and 0xFF)
        dictionary.ascii(">")
    }

    /** What proves a password (its hash and two salts), and the file's key under it. */
    private fun secret(
        password: ByteArray,
        user: ByteArray,
    ): Pair<ByteArray, ByteArray> {
        val validation = random(8)
        val key = random(8)
        val proof = hash(password, validation, user) + validation + key
        return proof to Aes(hash(password, key, user)).cbc(fileKey, ByteArray(16))
    }

    /** The permissions again, under the file's key: they cannot be changed without a password. */
    private fun sealedPermissions(permissions: Int): ByteArray {
        val block = random(16)
        for (i in 0 until 4) {
            block[i] = (permissions ushr (8 * i)).toByte()
            block[4 + i] = -1
        }
        "Tadb".forEachIndexed { i, c -> block[8 + i] = c.code.toByte() }
        return cipher.cbc(block, ByteArray(16)) // One block: the same as ECB
    }

    companion object {
        /** Bits a writer must set, and reading aloud, which no one may forbid any more. */
        private const val ALWAYS = -3904 or (1 shl 9)

        private const val MAX_PASSWORD = 127

        fun password(text: String): ByteArray =
            text.encodeToByteArray().let {
                if (it.size >
                    MAX_PASSWORD
                ) {
                    it.copyOf(MAX_PASSWORD)
                } else {
                    it
                }
            }

        /** Algorithm 2.B: rounds of AES and SHA-2 that depend on each other's result. */
        fun hash(
            password: ByteArray,
            salt: ByteArray,
            user: ByteArray,
        ): ByteArray {
            var k = Sha2.sha256(password + salt + user)
            var round = 0
            var last = 0
            while (round < 64 || last > round - 32) {
                val once = password + k + user
                val repeated = ByteArray(once.size * 64)
                for (i in 0 until 64) once.copyInto(repeated, i * once.size)
                val e = Aes(k.copyOf(16)).cbc(repeated, k.copyOfRange(16, 32))
                // The first 16 bytes as a number, modulo 3: 256 is 1 modulo 3, so their sum
                k =
                    when ((0 until 16).sumOf { e[it].toInt() and 0xFF } % 3) {
                        0 -> Sha2.sha256(e)
                        1 -> Sha2.sha384(e)
                        else -> Sha2.sha512(e)
                    }
                last = e.last().toInt() and 0xFF
                round++
            }
            return k.copyOf(32)
        }
    }
}
