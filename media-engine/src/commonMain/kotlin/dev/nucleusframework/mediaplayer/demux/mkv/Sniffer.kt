// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.mkv.Sniffer), Apache License 2.0.
// Nothing was left out.
package dev.nucleusframework.mediaplayer.demux.mkv

import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.ExtractorInput
import dev.nucleusframework.mediaplayer.demux.ParsableByteArray

/** Peeks from the input to determine whether it appears to be Matroska / WebM. */
@Suppress("MagicNumber")
internal class Sniffer {
    private val scratch = ParsableByteArray(8)
    private var peekLength = 0

    /** See [dev.nucleusframework.mediaplayer.demux.Extractor.sniff]. */
    fun sniff(input: ExtractorInput): Boolean {
        val inputLength = input.length
        val searchAll = inputLength == C.LENGTH_UNSET || inputLength > SEARCH_LENGTH
        val bytesToSearch = if (searchAll) SEARCH_LENGTH else inputLength.toInt()
        // Find four bytes equal to ID_EBML near the start of the input.
        input.peekFully(scratch.data, 0, 4)
        var tag = scratch.readUnsignedInt()
        peekLength = 4
        while (tag != ID_EBML.toLong()) {
            if (++peekLength == bytesToSearch) {
                return false
            }
            input.peekFully(scratch.data, 0, 1)
            // Media3 masks with the int literal 0xFFFFFF00, sign-extended to a long: kept as is.
            tag = (tag shl 8) and TAG_MASK
            tag = tag or (scratch.data[0].toLong() and 0xFF)
        }

        // Read the size of the EBML header and make sure it is within the stream.
        val headerSize = readUint(input)
        val headerStart = peekLength.toLong()
        if (headerSize == Long.MIN_VALUE ||
            (inputLength != C.LENGTH_UNSET && headerStart + headerSize >= inputLength)
        ) {
            return false
        }

        // Read the payload elements in the EBML header.
        while (peekLength < headerStart + headerSize) {
            val id = readUint(input)
            if (id == Long.MIN_VALUE) {
                return false
            }
            val size = readUint(input)
            if (size < 0 || size > Int.MAX_VALUE) {
                return false
            }
            if (size != 0L) {
                val sizeInt = size.toInt()
                input.advancePeekPosition(sizeInt)
                peekLength += sizeInt
            }
        }
        return peekLength.toLong() == headerStart + headerSize
    }

    /** Peeks a variable-length unsigned EBML integer from the input; [Long.MIN_VALUE] if invalid. */
    private fun readUint(input: ExtractorInput): Long {
        input.peekFully(scratch.data, 0, 1)
        var value = scratch.data[0].toInt() and 0xFF
        if (value == 0) {
            return Long.MIN_VALUE
        }
        var mask = 0x80
        var length = 0
        while (value and mask == 0) {
            mask = mask shr 1
            length++
        }
        value = value and mask.inv()
        input.peekFully(scratch.data, 1, length)
        for (i in 0 until length) {
            value = value shl 8
            value += scratch.data[i + 1].toInt() and 0xFF
        }
        peekLength += length + 1
        return value.toLong()
    }

    private companion object {
        /** The number of bytes to search for a valid header. */
        const val SEARCH_LENGTH = 1024
        const val ID_EBML = 0x1A45DFA3
        const val TAG_MASK = -0x100L
    }
}
