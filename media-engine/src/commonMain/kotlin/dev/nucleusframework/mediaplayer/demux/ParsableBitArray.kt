// Ported from AndroidX Media3 1.10.1 (androidx.media3.common.util.ParsableBitArray),
// Apache License 2.0.
package dev.nucleusframework.mediaplayer.demux

/** Wraps a byte array, providing methods to read from it bit by bit. */
@Suppress("MagicNumber")
internal class ParsableBitArray(
    var data: ByteArray = ByteArray(0),
    private var byteLimit: Int = data.size,
) {
    private var byteOffset = 0
    private var bitOffset = 0

    fun reset(data: ByteArray) = reset(data, data.size)

    fun reset(parsableByteArray: ParsableByteArray) {
        reset(parsableByteArray.data, parsableByteArray.limit())
        setPosition(parsableByteArray.getPosition() * 8)
    }

    fun reset(
        data: ByteArray,
        limit: Int,
    ) {
        this.data = data
        byteOffset = 0
        bitOffset = 0
        byteLimit = limit
    }

    fun bitsLeft(): Int = (byteLimit - byteOffset) * 8 - bitOffset

    fun getPosition(): Int = byteOffset * 8 + bitOffset

    fun getBytePosition(): Int {
        check(bitOffset == 0)
        return byteOffset
    }

    fun setPosition(position: Int) {
        byteOffset = position / 8
        bitOffset = position - byteOffset * 8
        assertValidOffset()
    }

    fun skipBit() {
        if (++bitOffset == 8) {
            bitOffset = 0
            byteOffset++
        }
        assertValidOffset()
    }

    fun skipBits(numBits: Int) {
        val numBytes = numBits / 8
        byteOffset += numBytes
        bitOffset += numBits - numBytes * 8
        if (bitOffset > 7) {
            byteOffset++
            bitOffset -= 8
        }
        assertValidOffset()
    }

    fun readBit(): Boolean {
        val returnValue = (data[byteOffset].toInt() and (0x80 shr bitOffset)) != 0
        skipBit()
        return returnValue
    }

    fun readBits(numBits: Int): Int {
        if (numBits == 0) return 0
        var returnValue = 0
        bitOffset += numBits
        while (bitOffset > 8) {
            bitOffset -= 8
            returnValue = returnValue or ((data[byteOffset++].toInt() and 0xFF) shl bitOffset)
        }
        returnValue = returnValue or ((data[byteOffset].toInt() and 0xFF) shr (8 - bitOffset))
        returnValue = returnValue and (-1 ushr (32 - numBits))
        if (bitOffset == 8) {
            bitOffset = 0
            byteOffset++
        }
        assertValidOffset()
        return returnValue
    }

    fun readBitsToLong(numBits: Int): Long {
        if (numBits <= 32) return readBits(numBits).toLong() and 0xFFFFFFFFL
        val high = readBits(numBits - 32).toLong()
        val low = readBits(32).toLong() and 0xFFFFFFFFL
        return (high shl 32) or low
    }

    fun byteAlign() {
        if (bitOffset == 0) return
        bitOffset = 0
        byteOffset++
        assertValidOffset()
    }

    fun readBytes(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ) {
        check(bitOffset == 0)
        data.copyInto(buffer, offset, byteOffset, byteOffset + length)
        byteOffset += length
        assertValidOffset()
    }

    fun skipBytes(length: Int) {
        check(bitOffset == 0)
        byteOffset += length
        assertValidOffset()
    }

    fun readBytesAsString(length: Int): String {
        val bytes = ByteArray(length)
        readBytes(bytes, 0, length)
        return bytes.decodeToString()
    }

    private fun assertValidOffset() {
        check(byteOffset >= 0 && (byteOffset < byteLimit || (byteOffset == byteLimit && bitOffset == 0)))
    }
}
