// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.ogg.DefaultOggSeeker), Apache License 2.0.
// Nothing left out; the BigInteger position estimate is an overflow-checked multiply-divide.
package dev.nucleusframework.mediaplayer.demux.ogg

import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.DemuxUtil
import dev.nucleusframework.mediaplayer.demux.EOFException
import dev.nucleusframework.mediaplayer.demux.ExtractorInput
import dev.nucleusframework.mediaplayer.demux.ExtractorUtil
import dev.nucleusframework.mediaplayer.demux.IOException
import dev.nucleusframework.mediaplayer.demux.SeekMap
import dev.nucleusframework.mediaplayer.demux.SeekPoint
import kotlin.math.abs

/**
 * Seeks in an Ogg stream by bisection over the pages' granule positions.
 *
 * @param streamReader The [StreamReader] that owns this seeker.
 * @param payloadStartPosition Start position of the payload (inclusive).
 * @param payloadEndPosition End position of the payload (exclusive).
 * @param firstPayloadPageSize The total size of the first payload page, in bytes.
 * @param firstPayloadPageGranulePosition The granule position of the first payload page.
 * @param firstPayloadPageIsLastPage Whether the first payload page is also the last page.
 */
@Suppress("MagicNumber")
internal class DefaultOggSeeker(
    private val streamReader: StreamReader,
    private val payloadStartPosition: Long,
    private val payloadEndPosition: Long,
    firstPayloadPageSize: Long,
    firstPayloadPageGranulePosition: Long,
    firstPayloadPageIsLastPage: Boolean,
) : OggSeeker {
    private val pageHeader = OggPageHeader()
    private var state: Int
    private var totalGranules = 0L
    private var positionBeforeSeekToEnd = 0L
    private var targetGranule = 0L
    private var start = 0L
    private var end = 0L
    private var startGranule = 0L
    private var endGranule = 0L

    init {
        require(payloadStartPosition >= 0 && payloadEndPosition > payloadStartPosition)
        if (firstPayloadPageSize == payloadEndPosition - payloadStartPosition || firstPayloadPageIsLastPage) {
            totalGranules = firstPayloadPageGranulePosition
            state = STATE_IDLE
        } else {
            state = STATE_SEEK_TO_END
        }
    }

    override fun read(input: ExtractorInput): Long =
        when (state) {
            STATE_IDLE -> -1
            STATE_SEEK_TO_END -> {
                positionBeforeSeekToEnd = input.position
                state = STATE_READ_LAST_PAGE
                // Seek to the end just before the last page of stream to get the duration.
                val lastPageSearchPosition = payloadEndPosition - OggPageHeader.MAX_PAGE_SIZE
                if (lastPageSearchPosition > positionBeforeSeekToEnd) lastPageSearchPosition else readLastPage(input)
            }
            STATE_READ_LAST_PAGE -> readLastPage(input)
            STATE_SEEK -> {
                val position = getNextSeekPosition(input)
                if (position != C.INDEX_UNSET.toLong()) {
                    position
                } else {
                    state = STATE_SKIP
                    skip(input)
                }
            }
            STATE_SKIP -> skip(input)
            else -> error("Unexpected state: $state")
        }

    private fun readLastPage(input: ExtractorInput): Long {
        totalGranules = readGranuleOfLastPage(input)
        state = STATE_IDLE
        return positionBeforeSeekToEnd
    }

    private fun skip(input: ExtractorInput): Long {
        skipToPageOfTargetGranule(input)
        state = STATE_IDLE
        return -(startGranule + 2)
    }

    override fun createSeekMap(): SeekMap? = if (totalGranules != 0L) OggSeekMap() else null

    override fun startSeek(targetGranule: Long) {
        this.targetGranule = DemuxUtil.constrainValue(targetGranule, 0, totalGranules - 1)
        state = STATE_SEEK
        start = payloadStartPosition
        end = payloadEndPosition
        startGranule = 0
        endGranule = totalGranules
    }

    /**
     * Performs a single step of a seeking binary search, returning the byte position from which
     * data should be provided for the next step, or [C.INDEX_UNSET] if the search has converged (then
     * [skipToPageOfTargetGranule] skips to the target page).
     */
    private fun getNextSeekPosition(input: ExtractorInput): Long {
        if (start == end) return C.INDEX_UNSET.toLong()
        val currentPosition = input.position
        if (!pageHeader.skipToNextPage(input, end)) {
            if (start == currentPosition) throw IOException("No ogg page can be found.")
            return start
        }
        pageHeader.populate(input, quiet = false)
        input.resetPeekPosition()
        val granuleDistance = targetGranule - pageHeader.granulePosition
        val pageSize = pageHeader.headerSize + pageHeader.bodySize
        if (granuleDistance in 0 until MATCH_RANGE) return C.INDEX_UNSET.toLong()
        if (granuleDistance < 0) {
            end = currentPosition
            endGranule = pageHeader.granulePosition
        } else {
            start = input.position + pageSize
            startGranule = pageHeader.granulePosition
        }
        if (end - start < MATCH_BYTE_RANGE) {
            end = start
            return start
        }
        val offset = pageSize * (if (granuleDistance <= 0) 2L else 1L)
        val nextPosition = input.position - offset + (granuleDistance * (end - start) / (endGranule - startGranule))
        return DemuxUtil.constrainValue(nextPosition, start, end - 1)
    }

    /** Skips forward to the start of the page containing [targetGranule]. */
    private fun skipToPageOfTargetGranule(input: ExtractorInput) {
        while (true) {
            // If skipToNextPage finds no page it advances to the end of the input, so populate
            // throws EOFException (quiet = false).
            pageHeader.skipToNextPage(input)
            pageHeader.populate(input, quiet = false)
            if (pageHeader.granulePosition > targetGranule) break
            input.skipFully(pageHeader.headerSize + pageHeader.bodySize)
            start = input.position
            startGranule = pageHeader.granulePosition
        }
        input.resetPeekPosition()
    }

    /**
     * Skips to the last Ogg page of the stream and returns its granule position: the total number
     * of samples per channel.
     */
    fun readGranuleOfLastPage(input: ExtractorInput): Long {
        pageHeader.reset()
        if (!pageHeader.skipToNextPage(input)) throw EOFException()
        pageHeader.populate(input, quiet = false)
        input.skipFully(pageHeader.headerSize + pageHeader.bodySize)
        var granulePosition = pageHeader.granulePosition
        while (pageHeader.type and 0x04 != 0x04 &&
            pageHeader.skipToNextPage(input) &&
            input.position < payloadEndPosition
        ) {
            val hasPopulated = pageHeader.populate(input, quiet = true)
            if (!hasPopulated || !ExtractorUtil.skipFullyQuietly(input, pageHeader.headerSize + pageHeader.bodySize)) {
                // The input file contains a partial page at the end. Ignore it and return the
                // granule position of the last complete page.
                return granulePosition
            }
            granulePosition = pageHeader.granulePosition
        }
        return granulePosition
    }

    private inner class OggSeekMap : SeekMap {
        override val isSeekable: Boolean get() = true

        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            val targetGranule = streamReader.convertTimeToGranule(timeUs)
            var estimatedPosition =
                payloadStartPosition +
                    multiplyDivide(targetGranule, payloadEndPosition - payloadStartPosition, totalGranules) -
                    DEFAULT_OFFSET
            estimatedPosition =
                DemuxUtil.constrainValue(estimatedPosition, payloadStartPosition, payloadEndPosition - 1)
            return SeekMap.SeekPoints(SeekPoint(timeUs, estimatedPosition))
        }

        override val durationUs: Long get() = streamReader.convertGranuleToTime(totalGranules)
    }

    private companion object {
        const val MATCH_RANGE = 72_000L
        const val MATCH_BYTE_RANGE = 100_000L
        const val DEFAULT_OFFSET = 30_000L

        const val STATE_SEEK_TO_END = 0
        const val STATE_READ_LAST_PAGE = 1
        const val STATE_SEEK = 2
        const val STATE_SKIP = 3
        const val STATE_IDLE = 4

        /**
         * `a * b / c` without overflowing `a * b` (Media3 uses BigInteger, androidx/media#391): exact
         * while the product fits in a Long, through Double beyond it (common code has no BigInteger).
         */
        fun multiplyDivide(
            a: Long,
            b: Long,
            c: Long,
        ): Long =
            if (a == 0L || b == 0L || abs(a) <= Long.MAX_VALUE / abs(b)) {
                a * b / c
            } else {
                (a.toDouble() * b.toDouble() / c.toDouble()).toLong()
            }
    }
}
