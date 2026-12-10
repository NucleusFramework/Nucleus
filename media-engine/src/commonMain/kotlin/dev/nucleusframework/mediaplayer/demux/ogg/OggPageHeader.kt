// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.ogg.OggPageHeader), Apache License 2.0.
// Nothing left out.
package dev.nucleusframework.mediaplayer.demux.ogg

import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.ExtractorInput
import dev.nucleusframework.mediaplayer.demux.ExtractorUtil
import dev.nucleusframework.mediaplayer.demux.ParsableByteArray
import dev.nucleusframework.mediaplayer.demux.ParserException

/** Header of an Ogg page. */
@Suppress("MagicNumber")
internal class OggPageHeader {
    var revision = 0
    var type = 0

    /**
     * The absolute granule position of the page: the total number of samples from the start of the
     * file up to the *end* of the page. Samples partially in the page that continue on the next page
     * do not count.
     */
    var granulePosition = 0L
    var streamSerialNumber = 0L
    var pageSequenceNumber = 0L
    var pageChecksum = 0L
    var pageSegmentCount = 0
    var headerSize = 0
    var bodySize = 0

    /** Always [MAX_SEGMENT_COUNT] long: iterate up to [pageSegmentCount]. */
    val laces = IntArray(MAX_SEGMENT_COUNT)

    private val scratch = ParsableByteArray(MAX_SEGMENT_COUNT)

    /** Resets all primitive member fields to zero. */
    fun reset() {
        revision = 0
        type = 0
        granulePosition = 0
        streamSerialNumber = 0
        pageSequenceNumber = 0
        pageChecksum = 0
        pageSegmentCount = 0
        headerSize = 0
        bodySize = 0
    }

    /**
     * Advances through [input] looking for the 'OggS' capture pattern of the next page, peeking no
     * further than [limit] ([C.INDEX_UNSET]: the end of the input). Returns true with the read and
     * peek positions at the start of the page; otherwise false, with both at [limit] or the end of
     * the input, whichever is closer. [input]'s read and peek positions must be equal.
     */
    fun skipToNextPage(
        input: ExtractorInput,
        limit: Long = C.INDEX_UNSET.toLong(),
    ): Boolean {
        require(input.position == input.peekPosition)
        scratch.reset(CAPTURE_PATTERN_SIZE)
        while ((limit == C.INDEX_UNSET.toLong() || input.position + CAPTURE_PATTERN_SIZE < limit) &&
            ExtractorUtil.peekFullyQuietly(input, scratch.data, 0, CAPTURE_PATTERN_SIZE, allowEndOfInput = true)
        ) {
            scratch.setPosition(0)
            if (scratch.readUnsignedInt() == CAPTURE_PATTERN) {
                input.resetPeekPosition()
                return true
            }
            // Advance one byte before looking for the capture pattern again.
            input.skipFully(1)
        }
        // Move the read & peek positions to limit or end-of-input, whichever is closer.
        while ((limit == C.INDEX_UNSET.toLong() || input.position < limit) && input.skip(1) != C.RESULT_END_OF_INPUT) {
            // Keep skipping.
        }
        return false
    }

    /**
     * Peeks an Ogg page header into this object. When [quiet], returns false rather than throwing
     * when the header cannot be populated. Returns whether the header was entirely populated.
     */
    fun populate(
        input: ExtractorInput,
        quiet: Boolean,
    ): Boolean {
        reset()
        scratch.reset(EMPTY_PAGE_HEADER_SIZE)
        if (!ExtractorUtil.peekFullyQuietly(input, scratch.data, 0, EMPTY_PAGE_HEADER_SIZE, quiet) ||
            scratch.readUnsignedInt() != CAPTURE_PATTERN
        ) {
            return false
        }
        revision = scratch.readUnsignedByte()
        if (revision != 0x00) {
            if (quiet) return false
            throw ParserException.createForUnsupportedContainerFeature("unsupported bit stream revision")
        }
        type = scratch.readUnsignedByte()
        granulePosition = scratch.readLittleEndianLong()
        streamSerialNumber = scratch.readLittleEndianUnsignedInt()
        pageSequenceNumber = scratch.readLittleEndianUnsignedInt()
        pageChecksum = scratch.readLittleEndianUnsignedInt()
        pageSegmentCount = scratch.readUnsignedByte()
        headerSize = EMPTY_PAGE_HEADER_SIZE + pageSegmentCount
        // Calculate the total size of the header including the laces.
        scratch.reset(pageSegmentCount)
        if (!ExtractorUtil.peekFullyQuietly(input, scratch.data, 0, pageSegmentCount, quiet)) {
            return false
        }
        for (i in 0 until pageSegmentCount) {
            laces[i] = scratch.readUnsignedByte()
            bodySize += laces[i]
        }
        return true
    }

    companion object {
        const val EMPTY_PAGE_HEADER_SIZE = 27
        const val MAX_SEGMENT_COUNT = 255
        const val MAX_PAGE_PAYLOAD = 255 * 255
        const val MAX_PAGE_SIZE = EMPTY_PAGE_HEADER_SIZE + MAX_SEGMENT_COUNT + MAX_PAGE_PAYLOAD

        private const val CAPTURE_PATTERN = 0x4f676753L // OggS
        private const val CAPTURE_PATTERN_SIZE = 4
    }
}
