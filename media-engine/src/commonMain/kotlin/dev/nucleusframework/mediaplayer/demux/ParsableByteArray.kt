// Ported from AndroidX Media3 1.10.1 (androidx.media3.common.util.ParsableByteArray),
// Apache License 2.0. UTF-16 line reading is left out (no ported extractor reads it).
package dev.nucleusframework.mediaplayer.demux

/** Wraps a byte array, providing methods to read from it at a position. */
@Suppress("TooManyFunctions", "MagicNumber")
internal class ParsableByteArray {
    var data: ByteArray
        private set
    private var position = 0
    private var limit = 0

    constructor() {
        data = EMPTY
    }

    constructor(limit: Int) {
        data = ByteArray(limit)
        this.limit = limit
    }

    constructor(data: ByteArray) {
        this.data = data
        limit = data.size
    }

    constructor(data: ByteArray, limit: Int) {
        this.data = data
        this.limit = limit
    }

    fun reset(limit: Int) = reset(if (capacity() < limit) ByteArray(limit) else data, limit)

    fun reset(data: ByteArray) = reset(data, data.size)

    fun reset(
        data: ByteArray,
        limit: Int,
    ) {
        this.data = data
        this.limit = limit
        position = 0
    }

    fun ensureCapacity(requiredCapacity: Int) {
        if (requiredCapacity > capacity()) data = data.copyOf(requiredCapacity)
    }

    fun bytesLeft(): Int = maxOf(limit - position, 0)

    fun limit(): Int = limit

    fun setLimit(limit: Int) {
        require(limit >= 0 && limit <= data.size)
        this.limit = limit
    }

    fun getPosition(): Int = position

    fun setPosition(position: Int) {
        require(position in 0..limit) { "position=$position, limit=$limit" }
        this.position = position
    }

    fun capacity(): Int = data.size

    fun skipBytes(bytes: Int) = setPosition(position + bytes)

    fun readBytes(
        bitArray: ParsableBitArray,
        length: Int,
    ) {
        readBytes(bitArray.data, 0, length)
        bitArray.setPosition(0)
    }

    fun readBytes(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ) {
        data.copyInto(buffer, offset, position, position + length)
        position += length
    }

    fun peekUnsignedByte(): Int = data[position].toInt() and 0xFF

    fun peekChar(): Char = (((data[position].toInt() and 0xFF) shl 8) or (data[position + 1].toInt() and 0xFF)).toChar()

    fun peekUnsignedInt24(): Int {
        if (bytesLeft() < 3) throw IndexOutOfBoundsException("position=$position, limit=$limit")
        val result = readUnsignedInt24()
        position -= 3
        return result
    }

    fun peekInt(): Int {
        if (bytesLeft() < 4) throw IndexOutOfBoundsException("position=$position, limit=$limit")
        val result = readInt()
        position -= 4
        return result
    }

    private fun u(i: Int): Int = data[i].toInt() and 0xFF

    private fun ul(i: Int): Long = data[i].toLong() and 0xFF

    fun readUnsignedByte(): Int = u(position++)

    fun readUnsignedShort(): Int = (u(position++) shl 8) or u(position++)

    fun readLittleEndianUnsignedShort(): Int = u(position++) or (u(position++) shl 8)

    fun readShort(): Short = ((u(position++) shl 8) or u(position++)).toShort()

    fun readLittleEndianShort(): Short = (u(position++) or (u(position++) shl 8)).toShort()

    fun readUnsignedInt24(): Int = (u(position++) shl 16) or (u(position++) shl 8) or u(position++)

    fun readInt24(): Int = ((u(position++) shl 24) shr 8) or (u(position++) shl 8) or u(position++)

    fun readLittleEndianInt24(): Int = u(position++) or (u(position++) shl 8) or (u(position++) shl 16)

    fun readLittleEndianUnsignedInt24(): Int = readLittleEndianInt24()

    fun readUnsignedInt(): Long =
        (ul(position++) shl 24) or (ul(position++) shl 16) or (ul(position++) shl 8) or ul(position++)

    fun readLittleEndianUnsignedInt(): Long =
        ul(position++) or (ul(position++) shl 8) or (ul(position++) shl 16) or (ul(position++) shl 24)

    fun readInt(): Int = (u(position++) shl 24) or (u(position++) shl 16) or (u(position++) shl 8) or u(position++)

    fun readLittleEndianInt(): Int =
        u(position++) or (u(position++) shl 8) or (u(position++) shl 16) or (u(position++) shl 24)

    fun readLong(): Long {
        var result = 0L
        repeat(8) { result = (result shl 8) or ul(position++) }
        return result
    }

    fun readLittleEndianLong(): Long {
        var result = 0L
        for (i in 0 until 8) result = result or (ul(position++) shl (8 * i))
        return result
    }

    fun readUnsignedFixedPoint1616(): Int {
        val result = (u(position++) shl 8) or u(position++)
        position += 2 // Skip the non-integer portion.
        return result
    }

    fun readSynchSafeInt(): Int {
        val b1 = readUnsignedByte()
        val b2 = readUnsignedByte()
        val b3 = readUnsignedByte()
        val b4 = readUnsignedByte()
        return (b1 shl 21) or (b2 shl 14) or (b3 shl 7) or b4
    }

    fun readUnsignedIntToInt(): Int {
        val result = readInt()
        check(result >= 0) { "Top bit not zero: $result" }
        return result
    }

    fun readLittleEndianUnsignedIntToInt(): Int {
        val result = readLittleEndianInt()
        check(result >= 0) { "Top bit not zero: $result" }
        return result
    }

    fun readUnsignedLongToLong(): Long {
        val result = readLong()
        check(result >= 0) { "Top bit not zero: $result" }
        return result
    }

    fun readFloat(): Float = Float.fromBits(readInt())

    fun readDouble(): Double = Double.fromBits(readLong())

    fun readString(length: Int): String {
        val result = data.decodeToString(position, position + length)
        position += length
        return result
    }

    /** ISO-8859-1 / US-ASCII: one char per byte. */
    fun readLatin1String(length: Int): String {
        val chars = CharArray(length) { (data[position + it].toInt() and 0xFF).toChar() }
        position += length
        return chars.concatToString()
    }

    fun readNullTerminatedString(length: Int): String {
        if (length == 0) return ""
        var stringLength = length
        val lastIndex = position + length - 1
        if (lastIndex < limit && data[lastIndex].toInt() == 0) stringLength--
        val result = data.decodeToString(position, position + stringLength)
        position += length
        return result
    }

    fun readNullTerminatedString(): String? = readDelimiterTerminatedString('\u0000')

    fun readDelimiterTerminatedString(delimiter: Char): String? {
        if (bytesLeft() == 0) return null
        var stringLimit = position
        while (stringLimit < limit && data[stringLimit].toInt() != delimiter.code) stringLimit++
        val string = data.decodeToString(position, stringLimit)
        position = stringLimit
        if (position < limit) position++
        return string
    }

    /** Reads a UTF-8 line (a BOM skipped), terminated by `\n`, `\r` or `\r\n`; null at the end. */
    fun readLine(): String? {
        if (bytesLeft() == 0) return null
        if (bytesLeft() >= 3 && u(position) == 0xEF && u(position + 1) == 0xBB && u(position + 2) == 0xBF) position += 3
        var lineLimit = position
        while (lineLimit < limit &&
            data[lineLimit].toInt() != '\n'.code &&
            data[lineLimit].toInt() != '\r'.code
        ) {
            lineLimit++
        }
        val line = data.decodeToString(position, lineLimit)
        position = lineLimit
        if (position == limit) return line
        if (data[position].toInt() == '\r'.code) {
            position++
            if (position == limit) return line
        }
        if (data[position].toInt() == '\n'.code) position++
        return line
    }

    fun readUtf8EncodedLong(): Long {
        var length = 0
        var value = data[position].toLong()
        for (j in 7 downTo 0) {
            if (value and (1L shl j) == 0L) {
                if (j < 6) {
                    value = value and ((1L shl j) - 1)
                    length = 7 - j
                } else if (j == 7) {
                    length = 1
                }
                break
            }
        }
        if (length == 0) throw NumberFormatException("Invalid UTF-8 sequence first byte: $value")
        for (i in 1 until length) {
            val x = data[position + i].toInt()
            if (x and 0xC0 != 0x80) throw NumberFormatException("Invalid UTF-8 sequence continuation byte: $value")
            value = (value shl 6) or (x and 0x3F).toLong()
        }
        position += length
        return value
    }

    fun readUnsignedLeb128ToLong(): Long {
        var value = 0L
        for (i in 0 until 9) {
            check(position != limit) { "Attempting to read a byte over the limit." }
            val currentByte = readUnsignedByte().toLong()
            value = value or ((currentByte and 0x7F) shl (i * 7))
            if (currentByte and 0x80 == 0L) break
        }
        return value
    }

    fun readUnsignedLeb128ToInt(): Int = readUnsignedLeb128ToLong().toInt()

    private companion object {
        val EMPTY = ByteArray(0)
    }
}
