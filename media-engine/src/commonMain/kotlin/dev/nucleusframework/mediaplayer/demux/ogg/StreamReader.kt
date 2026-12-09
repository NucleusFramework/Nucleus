// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.ogg.StreamReader), Apache License 2.0.
// Nothing left out.
package dev.nucleusframework.mediaplayer.demux.ogg

import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.Extractor
import dev.nucleusframework.mediaplayer.demux.ExtractorInput
import dev.nucleusframework.mediaplayer.demux.ExtractorOutput
import dev.nucleusframework.mediaplayer.demux.Format
import dev.nucleusframework.mediaplayer.demux.ParsableByteArray
import dev.nucleusframework.mediaplayer.demux.PositionHolder
import dev.nucleusframework.mediaplayer.demux.SeekMap
import dev.nucleusframework.mediaplayer.demux.TrackOutput

/** Reads the packets of one Ogg logical stream: its headers, then its payload as samples. */
internal abstract class StreamReader {
    /** What the header packets yield. */
    class SetupData {
        var format: Format? = null
        var oggSeeker: OggSeeker? = null
    }

    private val oggPacket = OggPacket()
    private var trackOutput: TrackOutput? = null
    private var extractorOutput: ExtractorOutput? = null
    private var oggSeeker: OggSeeker? = null
    private var targetGranule = 0L
    private var payloadStartPosition = 0L
    private var currentGranule = 0L
    private var state = STATE_READ_HEADERS
    private var sampleRate = 0
    private var setupData = SetupData()
    private var lengthOfReadPacket = 0L
    private var seekMapSet = false
    private var formatSet = false

    fun init(
        output: ExtractorOutput,
        trackOutput: TrackOutput,
    ) {
        extractorOutput = output
        this.trackOutput = trackOutput
        reset(true)
    }

    /** Resets the state of this reader; [headerData]: the parsed header data too. */
    protected open fun reset(headerData: Boolean) {
        if (headerData) {
            setupData = SetupData()
            payloadStartPosition = 0
            state = STATE_READ_HEADERS
        } else {
            state = STATE_SKIP_HEADERS
        }
        targetGranule = -1
        currentGranule = 0
    }

    /** See [Extractor.seek]. */
    fun seek(
        position: Long,
        timeUs: Long,
    ) {
        oggPacket.reset()
        if (position == 0L) {
            reset(!seekMapSet)
        } else if (state != STATE_READ_HEADERS) {
            targetGranule = convertTimeToGranule(timeUs)
            checkNotNull(oggSeeker).startSeek(targetGranule)
            state = STATE_READ_PAYLOAD
        }
    }

    /** See [Extractor.read]. */
    fun read(
        input: ExtractorInput,
        seekPosition: PositionHolder,
    ): Int {
        checkNotNull(trackOutput)
        checkNotNull(extractorOutput)
        return when (state) {
            STATE_READ_HEADERS -> readHeadersAndUpdateState(input)
            STATE_SKIP_HEADERS -> {
                input.skipFully(payloadStartPosition.toInt())
                state = STATE_READ_PAYLOAD
                Extractor.RESULT_CONTINUE
            }
            STATE_READ_PAYLOAD -> readPayload(input, seekPosition)
            STATE_END_OF_INPUT -> C.RESULT_END_OF_INPUT
            else -> error("Unexpected state: $state")
        }
    }

    /** Reads every header packet; false when the input ends first. */
    private fun readHeaders(input: ExtractorInput): Boolean {
        while (true) {
            if (!oggPacket.populate(input)) {
                state = STATE_END_OF_INPUT
                return false
            }
            lengthOfReadPacket = input.position - payloadStartPosition
            if (readHeaders(oggPacket.payload, payloadStartPosition, setupData)) {
                payloadStartPosition = input.position
            } else {
                return true // The current packet is not a header: all headers have been read.
            }
        }
    }

    @Suppress("MagicNumber")
    private fun readHeadersAndUpdateState(input: ExtractorInput): Int {
        if (!readHeaders(input)) return Extractor.RESULT_END_OF_INPUT
        val format = checkNotNull(setupData.format)
        sampleRate = format.sampleRate
        if (!formatSet) {
            checkNotNull(trackOutput).format(format)
            formatSet = true
        }
        val seeker = setupData.oggSeeker
        oggSeeker =
            if (seeker != null) {
                seeker
            } else if (input.length == C.LENGTH_UNSET) {
                UnseekableOggSeeker()
            } else {
                val firstPayloadPageHeader = oggPacket.pageHeader
                val isLastPage = firstPayloadPageHeader.type and 0x04 != 0 // Type 4 is end of stream.
                DefaultOggSeeker(
                    streamReader = this,
                    payloadStartPosition = payloadStartPosition,
                    payloadEndPosition = input.length,
                    firstPayloadPageSize =
                        (firstPayloadPageHeader.headerSize + firstPayloadPageHeader.bodySize)
                            .toLong(),
                    firstPayloadPageGranulePosition = firstPayloadPageHeader.granulePosition,
                    firstPayloadPageIsLastPage = isLastPage,
                )
            }
        state = STATE_READ_PAYLOAD
        // First payload packet. Trim the payload array of the ogg packet after headers have been read.
        oggPacket.trimPayload()
        return Extractor.RESULT_CONTINUE
    }

    private fun readPayload(
        input: ExtractorInput,
        seekPosition: PositionHolder,
    ): Int {
        val seeker = checkNotNull(oggSeeker)
        val trackOutput = checkNotNull(trackOutput)
        val position = seeker.read(input)
        if (position >= 0) {
            seekPosition.position = position
            return Extractor.RESULT_SEEK
        } else if (position < -1) {
            onSeekEnd(-(position + 2))
        }
        if (!seekMapSet) {
            val seekMap = checkNotNull(seeker.createSeekMap())
            checkNotNull(extractorOutput).seekMap(seekMap)
            trackOutput.durationUs(seekMap.durationUs)
            seekMapSet = true
        }
        if (lengthOfReadPacket > 0 || oggPacket.populate(input)) {
            lengthOfReadPacket = 0
            val payload = oggPacket.payload
            val granulesInPacket = preparePayload(payload)
            if (granulesInPacket >= 0 && currentGranule + granulesInPacket >= targetGranule) {
                // Calculate the time and send the payload data to the codec.
                val timeUs = convertGranuleToTime(currentGranule)
                trackOutput.sampleData(payload, payload.limit())
                trackOutput.sampleMetadata(timeUs, C.BUFFER_FLAG_KEY_FRAME, payload.limit(), 0, null)
                targetGranule = -1
            }
            currentGranule += granulesInPacket
        } else {
            state = STATE_END_OF_INPUT
            return Extractor.RESULT_END_OF_INPUT
        }
        return Extractor.RESULT_CONTINUE
    }

    /** Converts a granule value to a time in microseconds. */
    open fun convertGranuleToTime(granule: Long): Long = (granule * C.MICROS_PER_SECOND) / sampleRate

    /** Converts a time in microseconds to a granule value. */
    open fun convertTimeToGranule(timeUs: Long): Long = (sampleRate * timeUs) / C.MICROS_PER_SECOND

    /**
     * Prepares the payload of [packet] for the [TrackOutput]; returns its number of granules, or -1
     * if the packet holds no payload data.
     */
    protected abstract fun preparePayload(packet: ParsableByteArray): Long

    /**
     * Reads [packet] (at [position]) if it is a header packet, filling [setupData]; returns whether
     * it was one. [SetupData.format] is set once it returns false.
     */
    protected abstract fun readHeaders(
        packet: ParsableByteArray,
        position: Long,
        setupData: SetupData,
    ): Boolean

    /** Called at the end of a seek, with the granule at the current input position. */
    protected open fun onSeekEnd(currentGranule: Long) {
        this.currentGranule = currentGranule
    }

    private class UnseekableOggSeeker : OggSeeker {
        override fun read(input: ExtractorInput): Long = -1

        override fun startSeek(targetGranule: Long) {
            // Do nothing.
        }

        override fun createSeekMap(): SeekMap = SeekMap.Unseekable(C.TIME_UNSET)
    }

    private companion object {
        const val STATE_READ_HEADERS = 0
        const val STATE_SKIP_HEADERS = 1
        const val STATE_READ_PAYLOAD = 2
        const val STATE_END_OF_INPUT = 3
    }
}
