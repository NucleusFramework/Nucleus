// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.mkv.VarintReader), Apache License 2.0.
// Nothing was left out.
package dev.nucleusframework.mediaplayer.demux.mkv

import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.ExtractorInput

/** Reads EBML variable-length integers (varints) from an [ExtractorInput]. */
@Suppress("MagicNumber")
internal class VarintReader {
    private val scratch = ByteArray(8)
    private var state = STATE_BEGIN_READING

    /** The number of bytes occupied by the most recently parsed varint. */
    var lastLength: Int = 0
        private set

    /** Resets the reader to start reading a new variable-length integer. */
    fun reset() {
        state = STATE_BEGIN_READING
        lastLength = 0
    }

    /**
     * Reads an EBML variable-length integer (varint) from [input].
     *
     * Returns the read value, [C.RESULT_END_OF_INPUT] when the end of the input is reached before
     * a byte was read and [allowEndOfInput] is true, or [C.RESULT_MAX_LENGTH_EXCEEDED] when the
     * varint is longer than [maximumAllowedLength].
     */
    fun readUnsignedVarint(
        input: ExtractorInput,
        allowEndOfInput: Boolean,
        removeLengthMask: Boolean,
        maximumAllowedLength: Int,
    ): Long {
        if (state == STATE_BEGIN_READING) {
            // Read the first byte to establish the length.
            if (!input.readFully(scratch, 0, 1, allowEndOfInput)) {
                return C.RESULT_END_OF_INPUT.toLong()
            }
            val firstByte = scratch[0].toInt() and 0xFF
            lastLength = parseUnsignedVarintLength(firstByte)
            check(lastLength != C.LENGTH_UNSET.toInt()) { "No valid varint length mask found" }
            state = STATE_READ_CONTENTS
        }

        if (lastLength > maximumAllowedLength) {
            state = STATE_BEGIN_READING
            return C.RESULT_MAX_LENGTH_EXCEEDED.toLong()
        }

        if (lastLength != 1) {
            // Read the remaining bytes.
            input.readFully(scratch, 1, lastLength - 1)
        }

        state = STATE_BEGIN_READING
        return assembleVarint(scratch, lastLength, removeLengthMask)
    }

    companion object {
        private const val STATE_BEGIN_READING = 0
        private const val STATE_READ_CONTENTS = 1

        /** The first byte of a variable-length integer (varint) will have one of these bit masks. */
        private val VARINT_LENGTH_MASKS = longArrayOf(0x80L, 0x40L, 0x20L, 0x10L, 0x08L, 0x04L, 0x02L, 0x01L)

        /** The length of the varint whose first byte is [firstByte], or [C.LENGTH_UNSET] if invalid. */
        fun parseUnsignedVarintLength(firstByte: Int): Int {
            var varIntLength = C.LENGTH_UNSET.toInt()
            for (i in VARINT_LENGTH_MASKS.indices) {
                if (VARINT_LENGTH_MASKS[i] and firstByte.toLong() != 0L) {
                    varIntLength = i + 1
                    break
                }
            }
            return varIntLength
        }

        /** Assembles a varint from the first [varintLength] bytes of [varintBytes]. */
        fun assembleVarint(
            varintBytes: ByteArray,
            varintLength: Int,
            removeLengthMask: Boolean,
        ): Long {
            var varint = varintBytes[0].toLong() and 0xFFL
            if (removeLengthMask) {
                varint = varint and VARINT_LENGTH_MASKS[varintLength - 1].inv()
            }
            for (i in 1 until varintLength) {
                varint = (varint shl 8) or (varintBytes[i].toLong() and 0xFFL)
            }
            return varint
        }
    }
}
