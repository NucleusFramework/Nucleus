// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.ogg.OggPacket), Apache License 2.0.
// Nothing left out.
package dev.nucleusframework.mediaplayer.demux.ogg

import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.ExtractorInput
import dev.nucleusframework.mediaplayer.demux.ExtractorUtil
import dev.nucleusframework.mediaplayer.demux.ParsableByteArray

/** Reassembles Ogg packets from the pages of a stream. */
@Suppress("MagicNumber")
internal class OggPacket {
    /**
     * The header of the last page read, or an empty header if no packet was populated yet. Mutable:
     * updated by later calls to [populate].
     */
    val pageHeader = OggPageHeader()

    /** The packet's payload. */
    val payload = ParsableByteArray(ByteArray(OggPageHeader.MAX_PAGE_PAYLOAD), 0)

    private var currentSegmentIndex = C.INDEX_UNSET
    private var segmentCount = 0
    private var populated = false

    /** Resets this reader. */
    fun reset() {
        pageHeader.reset()
        payload.reset(0)
        currentSegmentIndex = C.INDEX_UNSET
        populated = false
    }

    /**
     * Reads the next packet of the Ogg stream. After an I/O error the caller calls it again so a
     * packet spanning several pages resumes. Returns false when the input ends before the whole
     * packet was read.
     */
    fun populate(input: ExtractorInput): Boolean {
        if (populated) {
            populated = false
            payload.reset(0)
        }
        while (!populated) {
            if (currentSegmentIndex < 0) {
                // We're at the start of a page.
                if (!pageHeader.skipToNextPage(input) || !pageHeader.populate(input, quiet = true)) {
                    return false
                }
                var segmentIndex = 0
                var bytesToSkip = pageHeader.headerSize
                if (pageHeader.type and 0x01 == 0x01 && payload.limit() == 0) {
                    // After seeking, the first packet may be the remainder of a continued packet,
                    // which has to be discarded.
                    bytesToSkip += calculatePacketSize(segmentIndex)
                    segmentIndex += segmentCount
                }
                if (!ExtractorUtil.skipFullyQuietly(input, bytesToSkip)) {
                    return false
                }
                currentSegmentIndex = segmentIndex
            }
            val size = calculatePacketSize(currentSegmentIndex)
            val segmentIndex = currentSegmentIndex + segmentCount
            if (size > 0) {
                payload.ensureCapacity(payload.limit() + size)
                if (!ExtractorUtil.readFullyQuietly(input, payload.data, payload.limit(), size)) {
                    return false
                }
                payload.setLimit(payload.limit() + size)
                populated = pageHeader.laces[segmentIndex - 1] != 255
            }
            // Advance now since we are sure reading didn't throw an exception.
            currentSegmentIndex = if (segmentIndex == pageHeader.pageSegmentCount) C.INDEX_UNSET else segmentIndex
        }
        return true
    }

    /** Trims the packet data array. */
    fun trimPayload() {
        if (payload.data.size == OggPageHeader.MAX_PAGE_PAYLOAD) return
        payload.reset(payload.data.copyOf(maxOf(OggPageHeader.MAX_PAGE_PAYLOAD, payload.limit())), payload.limit())
    }

    /** The size of the packet starting at segment [startSegmentIndex]; sets [segmentCount]. */
    private fun calculatePacketSize(startSegmentIndex: Int): Int {
        segmentCount = 0
        var size = 0
        while (startSegmentIndex + segmentCount < pageHeader.pageSegmentCount) {
            val segmentLength = pageHeader.laces[startSegmentIndex + segmentCount++]
            size += segmentLength
            // Packets end at the first lace < 255.
            if (segmentLength != 255) break
        }
        return size
    }
}
