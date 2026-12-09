// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.VorbisBitArray), Apache License 2.0.
// Nothing left out.
package dev.nucleusframework.mediaplayer.demux.ogg

/** Reads a byte array bit by bit, least significant bit first, as the Vorbis bitstream does. */
@Suppress("MagicNumber")
internal class VorbisBitArray(
    private val data: ByteArray,
) {
    private val byteLimit = data.size
    private var byteOffset = 0
    private var bitOffset = 0

    /** Resets the reading position to zero. */
    fun reset() {
        byteOffset = 0
        bitOffset = 0
    }

    fun readBit(): Boolean {
        val returnValue = (((data[byteOffset].toInt() and 0xFF) shr bitOffset) and 0x01) == 1
        skipBits(1)
        return returnValue
    }

    /** Reads up to 32 bits. */
    fun readBits(numBits: Int): Int {
        var tempByteOffset = byteOffset
        var bitsRead = minOf(numBits, 8 - bitOffset)
        var returnValue = ((data[tempByteOffset++].toInt() and 0xFF) shr bitOffset) and (0xFF shr (8 - bitsRead))
        while (bitsRead < numBits) {
            returnValue = returnValue or ((data[tempByteOffset++].toInt() and 0xFF) shl bitsRead)
            bitsRead += 8
        }
        returnValue = returnValue and (-1 ushr (32 - numBits))
        skipBits(numBits)
        return returnValue
    }

    fun skipBits(numBits: Int) {
        val numBytes = numBits / 8
        byteOffset += numBytes
        bitOffset += numBits - (numBytes * 8)
        if (bitOffset > 7) {
            byteOffset++
            bitOffset -= 8
        }
        assertValidOffset()
    }

    fun getPosition(): Int = byteOffset * 8 + bitOffset

    fun setPosition(position: Int) {
        byteOffset = position / 8
        bitOffset = position - (byteOffset * 8)
        assertValidOffset()
    }

    fun bitsLeft(): Int = (byteLimit - byteOffset) * 8 - bitOffset

    private fun assertValidOffset() {
        // It is fine for position to be at the end of the array, but no further.
        check(byteOffset >= 0 && (byteOffset < byteLimit || (byteOffset == byteLimit && bitOffset == 0)))
    }
}
