// The constants of FIPS 180-4 and FIPS 197.
@file:Suppress("MagicNumber")
@file:OptIn(ExperimentalUnsignedTypes::class)

package dev.nucleusframework.document.internal.crypto

/** SHA-256, SHA-384 and SHA-512 (FIPS 180-4), which the encryption of PDF 2.0 chains. */
internal object Sha2 {
    fun sha256(data: ByteArray): ByteArray {
        val message = padded(data, 64, 8)
        val h = IntArray(8) { (START_512[it] shr 32).toInt() }
        val w = IntArray(64)
        for (block in message.indices step 64) {
            for (i in 0 until 16) w[i] = int(message, block + 4 * i)
            for (i in 16 until 64) {
                val a = w[i - 15]
                val b = w[i - 2]
                w[i] = w[i - 16] + (a.rotateRight(7) xor a.rotateRight(18) xor (a ushr 3)) + w[i - 7] +
                    (b.rotateRight(17) xor b.rotateRight(19) xor (b ushr 10))
            }
            val v = h.copyOf()
            for (i in 0 until 64) {
                val s1 = v[4].rotateRight(6) xor v[4].rotateRight(11) xor v[4].rotateRight(25)
                val t1 = v[7] + s1 + ((v[4] and v[5]) xor (v[4].inv() and v[6])) + (ROUNDS[i] shr 32).toInt() + w[i]
                val s0 = v[0].rotateRight(2) xor v[0].rotateRight(13) xor v[0].rotateRight(22)
                val t2 = s0 + ((v[0] and v[1]) xor (v[0] and v[2]) xor (v[1] and v[2]))
                for (j in 7 downTo 1) v[j] = v[j - 1]
                v[4] += t1
                v[0] = t1 + t2
            }
            for (i in 0 until 8) h[i] += v[i]
        }
        return ByteArray(32) { (h[it / 4] ushr (24 - 8 * (it % 4))).toByte() }
    }

    fun sha384(data: ByteArray): ByteArray = long(data, START_384).copyOf(48)

    fun sha512(data: ByteArray): ByteArray = long(data, START_512)

    private fun long(
        data: ByteArray,
        start: ULongArray,
    ): ByteArray {
        val message = padded(data, 128, 16)
        val h = LongArray(8) { start[it].toLong() }
        val w = LongArray(80)
        val v = LongArray(8)
        for (block in message.indices step 128) {
            for (i in 0 until 16) {
                w[i] = (int(message, block + 8 * i).toLong() shl 32) or
                    (int(message, block + 8 * i + 4).toLong() and 0xFFFFFFFFL)
            }
            for (i in 16 until 80) {
                val a = w[i - 15]
                val b = w[i - 2]
                w[i] = w[i - 16] + (a.rotateRight(1) xor a.rotateRight(8) xor (a ushr 7)) + w[i - 7] +
                    (b.rotateRight(19) xor b.rotateRight(61) xor (b ushr 6))
            }
            h.copyInto(v)
            for (i in 0 until 80) {
                val s1 = v[4].rotateRight(14) xor v[4].rotateRight(18) xor v[4].rotateRight(41)
                val t1 = v[7] + s1 + ((v[4] and v[5]) xor (v[4].inv() and v[6])) + ROUNDS[i].toLong() + w[i]
                val s0 = v[0].rotateRight(28) xor v[0].rotateRight(34) xor v[0].rotateRight(39)
                val t2 = s0 + ((v[0] and v[1]) xor (v[0] and v[2]) xor (v[1] and v[2]))
                for (j in 7 downTo 1) v[j] = v[j - 1]
                v[4] += t1
                v[0] = t1 + t2
            }
            for (i in 0 until 8) h[i] += v[i]
        }
        return ByteArray(64) { (h[it / 8] ushr (56 - 8 * (it % 8))).toByte() }
    }

    /** A one bit, zeros, and the length in bits, up to a whole number of blocks. */
    private fun padded(
        data: ByteArray,
        block: Int,
        lengthBytes: Int,
    ): ByteArray {
        val size = (data.size + 1 + lengthBytes + block - 1) / block * block
        val out = data.copyOf(size)
        out[data.size] = 0x80.toByte()
        val bits = data.size * 8L
        for (i in 0 until 8) out[size - 1 - i] = (bits ushr (8 * i)).toByte()
        return out
    }

    private fun int(
        data: ByteArray,
        at: Int,
    ): Int =
        (data[at].toInt() shl 24) or ((data[at + 1].toInt() and 0xFF) shl 16) or
            ((data[at + 2].toInt() and 0xFF) shl 8) or (data[at + 3].toInt() and 0xFF)

    private val START_384 =
        ulongArrayOf(
            0xcbbb9d5dc1059ed8uL,
            0x629a292a367cd507uL,
            0x9159015a3070dd17uL,
            0x152fecd8f70e5939uL,
            0x67332667ffc00b31uL,
            0x8eb44a8768581511uL,
            0xdb0c2e0d64f98fa7uL,
            0x47b5481dbefa4fa4uL,
        )

    /** SHA-256 starts from the high halves of these, and takes those of [ROUNDS]. */
    private val START_512 =
        ulongArrayOf(
            0x6a09e667f3bcc908uL,
            0xbb67ae8584caa73buL,
            0x3c6ef372fe94f82buL,
            0xa54ff53a5f1d36f1uL,
            0x510e527fade682d1uL,
            0x9b05688c2b3e6c1fuL,
            0x1f83d9abfb41bd6buL,
            0x5be0cd19137e2179uL,
        )
    private val ROUNDS =
        ulongArrayOf(
            0x428a2f98d728ae22uL,
            0x7137449123ef65cduL,
            0xb5c0fbcfec4d3b2fuL,
            0xe9b5dba58189dbbcuL,
            0x3956c25bf348b538uL,
            0x59f111f1b605d019uL,
            0x923f82a4af194f9buL,
            0xab1c5ed5da6d8118uL,
            0xd807aa98a3030242uL,
            0x12835b0145706fbeuL,
            0x243185be4ee4b28cuL,
            0x550c7dc3d5ffb4e2uL,
            0x72be5d74f27b896fuL,
            0x80deb1fe3b1696b1uL,
            0x9bdc06a725c71235uL,
            0xc19bf174cf692694uL,
            0xe49b69c19ef14ad2uL,
            0xefbe4786384f25e3uL,
            0x0fc19dc68b8cd5b5uL,
            0x240ca1cc77ac9c65uL,
            0x2de92c6f592b0275uL,
            0x4a7484aa6ea6e483uL,
            0x5cb0a9dcbd41fbd4uL,
            0x76f988da831153b5uL,
            0x983e5152ee66dfabuL,
            0xa831c66d2db43210uL,
            0xb00327c898fb213fuL,
            0xbf597fc7beef0ee4uL,
            0xc6e00bf33da88fc2uL,
            0xd5a79147930aa725uL,
            0x06ca6351e003826fuL,
            0x142929670a0e6e70uL,
            0x27b70a8546d22ffcuL,
            0x2e1b21385c26c926uL,
            0x4d2c6dfc5ac42aeduL,
            0x53380d139d95b3dfuL,
            0x650a73548baf63deuL,
            0x766a0abb3c77b2a8uL,
            0x81c2c92e47edaee6uL,
            0x92722c851482353buL,
            0xa2bfe8a14cf10364uL,
            0xa81a664bbc423001uL,
            0xc24b8b70d0f89791uL,
            0xc76c51a30654be30uL,
            0xd192e819d6ef5218uL,
            0xd69906245565a910uL,
            0xf40e35855771202auL,
            0x106aa07032bbd1b8uL,
            0x19a4c116b8d2d0c8uL,
            0x1e376c085141ab53uL,
            0x2748774cdf8eeb99uL,
            0x34b0bcb5e19b48a8uL,
            0x391c0cb3c5c95a63uL,
            0x4ed8aa4ae3418acbuL,
            0x5b9cca4f7763e373uL,
            0x682e6ff3d6b2b8a3uL,
            0x748f82ee5defb2fcuL,
            0x78a5636f43172f60uL,
            0x84c87814a1f0ab72uL,
            0x8cc702081a6439ecuL,
            0x90befffa23631e28uL,
            0xa4506cebde82bde9uL,
            0xbef9a3f7b2c67915uL,
            0xc67178f2e372532buL,
            0xca273eceea26619cuL,
            0xd186b8c721c0c207uL,
            0xeada7dd6cde0eb1euL,
            0xf57d4f7fee6ed178uL,
            0x06f067aa72176fbauL,
            0x0a637dc5a2c898a6uL,
            0x113f9804bef90daeuL,
            0x1b710b35131c471buL,
            0x28db77f523047d84uL,
            0x32caab7b40c72493uL,
            0x3c9ebe0a15c9bebcuL,
            0x431d67c49c100d4cuL,
            0x4cc5d4becb3e42b6uL,
            0x597f299cfc657e2auL,
            0x5fcb6fab3ad6faecuL,
            0x6c44198c4a475817uL,
        )
}

/**
 * AES encryption (FIPS 197); a PDF writer never decrypts. Not hardened against timing: the keys
 * are the caller's own.
 */
internal class Aes(
    key: ByteArray,
) {
    private val rounds = key.size / 4 + 6
    private val schedule = IntArray(4 * (rounds + 1))

    init {
        require(key.size == 16 || key.size == 32) { "An AES key has 16 or 32 bytes, not ${key.size}" }
        val words = key.size / 4
        for (i in 0 until words) schedule[i] = word(key, 4 * i)
        var constant = 1
        for (i in words until schedule.size) {
            var t = schedule[i - 1]
            if (i % words == 0) {
                t = substitute(t.rotateLeft(8)) xor (constant shl 24)
                constant = double(constant)
            } else if (words > 6 && i % words == 4) {
                t = substitute(t)
            }
            schedule[i] = schedule[i - words] xor t
        }
    }

    /** CBC over whole blocks: [data] from [size] up is not read. */
    fun cbc(
        data: ByteArray,
        iv: ByteArray,
        size: Int = data.size,
    ): ByteArray {
        require(size % BLOCK == 0) { "Not whole blocks: $size" }
        val out = ByteArray(size)
        val state = IntArray(4) { word(iv, 4 * it) }
        for (at in 0 until size step BLOCK) {
            for (i in 0 until 4) state[i] = state[i] xor word(data, at + 4 * i)
            encrypt(state)
            for (i in 0 until BLOCK) out[at + i] = (state[i / 4] ushr (24 - 8 * (i % 4))).toByte()
        }
        return out
    }

    /** [size] bytes of [data], padded (PKCS 7), after their [iv]: what an encrypted PDF stream holds. */
    fun seal(
        data: ByteArray,
        size: Int,
        iv: ByteArray,
    ): ByteArray {
        val padding = BLOCK - size % BLOCK
        val padded = data.copyOf(size).copyOf(size + padding)
        padded.fill(padding.toByte(), size)
        return iv + cbc(padded, iv)
    }

    private fun encrypt(s: IntArray) {
        for (i in 0 until 4) s[i] = s[i] xor schedule[i]
        var a = s[0]
        var b = s[1]
        var c = s[2]
        var d = s[3]
        for (r in 1 until rounds) {
            val e = mix(a, b, c, d) xor schedule[4 * r]
            val f = mix(b, c, d, a) xor schedule[4 * r + 1]
            val g = mix(c, d, a, b) xor schedule[4 * r + 2]
            val h = mix(d, a, b, c) xor schedule[4 * r + 3]
            a = e
            b = f
            c = g
            d = h
        }
        s[0] = last(a, b, c, d) xor schedule[4 * rounds]
        s[1] = last(b, c, d, a) xor schedule[4 * rounds + 1]
        s[2] = last(c, d, a, b) xor schedule[4 * rounds + 2]
        s[3] = last(d, a, b, c) xor schedule[4 * rounds + 3]
    }

    private fun mix(
        a: Int,
        b: Int,
        c: Int,
        d: Int,
    ): Int =
        TABLE[a ushr 24] xor TABLE[(b ushr 16) and 0xFF].rotateRight(8) xor
            TABLE[(c ushr 8) and 0xFF].rotateRight(16) xor TABLE[d and 0xFF].rotateRight(24)

    private fun last(
        a: Int,
        b: Int,
        c: Int,
        d: Int,
    ): Int =
        (SBOX[a ushr 24] shl 24) or (SBOX[(b ushr 16) and 0xFF] shl 16) or
            (SBOX[(c ushr 8) and 0xFF] shl 8) or SBOX[d and 0xFF]

    private companion object {
        const val BLOCK = 16

        fun double(v: Int): Int = ((v shl 1) xor (if (v and 0x80 != 0) 0x11B else 0)) and 0xFF

        /** The inverse in GF(2^8), then the affine transformation, walking the field by its generator 3. */
        val SBOX: IntArray =
            IntArray(256).also { box ->
                var p = 1
                var q = 1
                do {
                    p = p xor double(p)
                    q = q xor (q shl 1)
                    q = q xor (q shl 2)
                    q = (q xor (q shl 4)) and 0xFF
                    if (q and 0x80 != 0) q = q xor 0x09
                    val x = q xor turn(q, 1) xor turn(q, 2) xor turn(q, 3) xor turn(q, 4)
                    box[p] = x xor 0x63
                } while (p != 1)
                box[0] = 0x63
            }

        fun turn(
            v: Int,
            by: Int,
        ): Int = ((v shl by) or (v ushr (8 - by))) and 0xFF

        /** SubBytes and MixColumns of a column's first byte; the others are its rotations. */
        val TABLE: IntArray =
            IntArray(256) {
                val s = SBOX[it]
                val two = double(s)
                (two shl 24) or (s shl 16) or (s shl 8) or (two xor s)
            }

        fun word(
            data: ByteArray,
            at: Int,
        ): Int =
            (data[at].toInt() shl 24) or ((data[at + 1].toInt() and 0xFF) shl 16) or
                ((data[at + 2].toInt() and 0xFF) shl 8) or (data[at + 3].toInt() and 0xFF)

        fun substitute(v: Int): Int =
            (SBOX[v ushr 24] shl 24) or (SBOX[(v ushr 16) and 0xFF] shl 16) or
                (SBOX[(v ushr 8) and 0xFF] shl 8) or SBOX[v and 0xFF]
    }
}
