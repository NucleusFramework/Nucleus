@file:Suppress("MagicNumber") // Byte shifts and masks.

package dev.nucleusframework.document.internal

import kotlin.math.abs

/** A growing byte buffer with the few spellings documents need. */
@Suppress("TooManyFunctions") // One per spelling.
internal class Bytes(
    capacity: Int = 256,
) {
    var data: ByteArray = ByteArray(capacity)
        private set
    var size: Int = 0
        private set

    private fun room(extra: Int) {
        val needed = size.toLong() + extra
        check(needed <= Int.MAX_VALUE - 8) { "A single object cannot exceed 2 GB" }
        if (needed > data.size) data = data.copyOf(maxOf(needed, minOf(data.size * 2L, Int.MAX_VALUE - 8L)).toInt())
    }

    fun byte(value: Int): Bytes {
        room(1)
        data[size++] = value.toByte()
        return this
    }

    fun bytes(
        source: ByteArray,
        from: Int = 0,
        to: Int = source.size,
    ): Bytes {
        room(to - from)
        source.copyInto(data, size, from, to)
        size += to - from
        return this
    }

    fun bytes(source: Bytes): Bytes = bytes(source.data, 0, source.size)

    fun u16(value: Int): Bytes = byte(value ushr 8).byte(value)

    fun u32(value: Int): Bytes = u16(value ushr 16).u16(value)

    fun setU32(
        at: Int,
        value: Int,
    ) {
        for (i in 0 until 4) data[at + i] = (value ushr (24 - 8 * i)).toByte()
    }

    fun align4(): Bytes {
        while (size % 4 != 0) byte(0)
        return this
    }

    /** ASCII only: operators, names and keywords the library spells itself. */
    fun ascii(text: String): Bytes {
        room(text.length)
        for (c in text) data[size++] = c.code.toByte()
        return this
    }

    fun int(value: Long): Bytes {
        if (value < 0) return byte('-'.code).int(-value)
        var digits = 1
        var bound = 10L
        while (digits < 19 && value >= bound) {
            digits++
            bound *= 10
        }
        room(digits)
        var rest = value
        for (i in digits - 1 downTo 0) {
            data[size + i] = ('0'.code + (rest % 10).toInt()).toByte()
            rest /= 10
        }
        size += digits
        return this
    }

    fun int(value: Int): Bytes = int(value.toLong())

    /** [value] with at most four decimals, never an exponent: the same text on every platform. */
    fun number(value: Double): Bytes = scaled(toUnits(value))

    fun number(value: Float): Bytes = number(value.toDouble())

    /** [value] with up to eight decimals, for scales and what they multiply. */
    fun precise(value: Float): Bytes {
        val magnitude = abs(value.toDouble())
        val units = (magnitude * PRECISE_SCALE + 0.5).toLong()
        if (value < 0 && units != 0L) byte('-'.code)
        int(units / PRECISE_SCALE)
        val fraction = units % PRECISE_SCALE
        if (fraction == 0L) return this
        return byte('.'.code).ascii(fraction.toString().padStart(8, '0').trimEnd('0'))
    }

    /** [units] ten-thousandths. */
    private fun scaled(units: Long): Bytes {
        if (units < 0) return byte('-'.code).scaled(-units)
        int(units / NUMBER_SCALE)
        var fraction = (units % NUMBER_SCALE).toInt()
        if (fraction == 0) return this
        byte('.'.code)
        var place = NUMBER_SCALE / 10
        while (fraction != 0) {
            byte('0'.code + fraction / place)
            fraction %= place
            place /= 10
        }
        return this
    }

    fun space(): Bytes = byte(' '.code)

    fun hex(value: Int): Bytes = byte(HEX[(value ushr 4) and 15].code).byte(HEX[value and 15].code)

    fun hex16(value: Int): Bytes = hex(value ushr 8).hex(value)

    fun ref(id: Int): Bytes = int(id).ascii(" 0 R")

    /** A PDF text string: printable ASCII as it is, anything else as UTF-16BE with its mark. */
    fun text(value: String): Bytes {
        if (value.all { it in ' '..'~' }) {
            byte('('.code)
            for (c in value) {
                if (c == '(' || c == ')' || c == '\\') byte('\\'.code)
                byte(c.code)
            }
            return byte(')'.code)
        }
        ascii("<FEFF")
        for (c in value.wellFormed()) hex16(c.code)
        return byte('>'.code)
    }

    /** A PDF name, its slash included; bytes outside the regular characters escaped. */
    fun name(value: String): Bytes {
        byte('/'.code)
        for (b in value.encodeToByteArray()) {
            val c = b.toInt() and 0xFF
            if (c in '!'.code..'~'.code && c.toChar() !in "#/()<>[]{}%") byte(c) else byte('#'.code).hex(c)
        }
        return this
    }

    fun toByteArray(): ByteArray = data.copyOf(size)

    fun clear() {
        size = 0
    }

    companion object {
        const val NUMBER_SCALE = 10_000
        private const val PRECISE_SCALE = 100_000_000L
        private const val HEX = "0123456789ABCDEF"

        /** What [text] stands for once read. */
        fun textBytes(text: String): ByteArray =
            if (text.all { it in ' '..'~' }) {
                text.encodeToByteArray()
            } else {
                Bytes()
                    .byte(0xFE)
                    .byte(0xFF)
                    .apply { for (c in text.wellFormed()) u16(c.code) }
                    .toByteArray()
            }

        /** Ten-thousandths, halves away from zero. The public API has checked the range. */
        fun toUnits(value: Double): Long =
            if (value <
                0
            ) {
                -(-value * NUMBER_SCALE + 0.5).toLong()
            } else {
                (value * NUMBER_SCALE + 0.5).toLong()
            }
    }
}

/** This text with every unpaired surrogate replaced by U+FFFD: UTF-16 a reader accepts. */
internal fun String.wellFormed(): String {
    if (none { it.isSurrogate() }) return this
    val out = StringBuilder(length)
    var i = 0
    while (i < length) {
        val c = this[i]
        if (c.isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate()) {
            out.append(c).append(this[++i])
        } else {
            out.append(if (c.isSurrogate()) '\uFFFD' else c)
        }
        i++
    }
    return out.toString()
}

/** The code points of this text, an unpaired surrogate read as U+FFFD, with where each one starts. */
internal inline fun String.forEachCodePoint(block: (codePoint: Int, start: Int, end: Int) -> Unit) {
    var i = 0
    while (i < length) {
        val c = this[i]
        if (c.isHighSurrogate() && i + 1 < length && this[i + 1].isLowSurrogate()) {
            block(0x10000 + ((c.code - 0xD800) shl 10) + (this[i + 1].code - 0xDC00), i, i + 2)
            i += 2
        } else {
            block(if (c.isSurrogate()) 0xFFFD else c.code, i, i + 1)
            i++
        }
    }
}

/** This code point as the user reads it in a message: `U+05D0`. */
internal fun codePointName(codePoint: Int): String = "U+" + codePoint.toString(16).uppercase().padStart(4, '0')
