@file:Suppress("MagicNumber")

// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.flv.FlvExtractor), Apache License 2.0.
// Left out: the ExtractorsFactory (DemuxerFormats instantiates it). Added: onMetaData's video
// values are handed to the video reader so its format carries the frame rate.

package dev.nucleusframework.mediaplayer.demux.flv

import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.Extractor
import dev.nucleusframework.mediaplayer.demux.ExtractorInput
import dev.nucleusframework.mediaplayer.demux.ExtractorOutput
import dev.nucleusframework.mediaplayer.demux.IndexSeekMap
import dev.nucleusframework.mediaplayer.demux.ParsableByteArray
import dev.nucleusframework.mediaplayer.demux.PositionHolder
import dev.nucleusframework.mediaplayer.demux.SeekMap

/** Extracts data from the FLV container format. */
@Suppress("MagicNumber")
internal class FlvExtractor : Extractor {
    private val scratch = ParsableByteArray(4)
    private val headerBuffer = ParsableByteArray(FLV_HEADER_SIZE)
    private val tagHeaderBuffer = ParsableByteArray(FLV_TAG_HEADER_SIZE)
    private val tagData = ParsableByteArray()
    private val metadataReader = ScriptTagPayloadReader()

    private var extractorOutput: ExtractorOutput? = null
    private var state = STATE_READING_FLV_HEADER
    private var outputFirstSample = false
    private var mediaTagTimestampOffsetUs = 0L
    private var bytesToNextTagHeader = 0
    private var tagType = 0
    private var tagDataSize = 0
    private var tagTimestampUs = 0L
    private var outputSeekMap = false
    private var audioReader: AudioTagPayloadReader? = null
    private var videoReader: VideoTagPayloadReader? = null

    override fun sniff(input: ExtractorInput): Boolean {
        // Check if file starts with "FLV" tag.
        input.peekFully(scratch.data, 0, 3)
        scratch.setPosition(0)
        if (scratch.readUnsignedInt24() != FLV_TAG) {
            return false
        }

        // Checking reserved flags are set to 0.
        input.peekFully(scratch.data, 0, 2)
        scratch.setPosition(0)
        if ((scratch.readUnsignedShort() and 0xFA) != 0) {
            return false
        }

        // Read data offset.
        input.peekFully(scratch.data, 0, 4)
        scratch.setPosition(0)
        val dataOffset = scratch.readInt()

        input.resetPeekPosition()
        input.advancePeekPosition(dataOffset)

        // Checking first "previous tag size" is set to 0.
        input.peekFully(scratch.data, 0, 4)
        scratch.setPosition(0)

        return scratch.readInt() == 0
    }

    override fun init(output: ExtractorOutput) {
        extractorOutput = output
    }

    override fun seek(
        position: Long,
        timeUs: Long,
    ) {
        if (position == 0L) {
            state = STATE_READING_FLV_HEADER
            outputFirstSample = false
        } else {
            state = STATE_READING_TAG_HEADER
        }
        bytesToNextTagHeader = 0
    }

    override fun read(
        input: ExtractorInput,
        seekPosition: PositionHolder,
    ): Int {
        val output = checkNotNull(extractorOutput)
        while (true) {
            when (state) {
                STATE_READING_FLV_HEADER -> if (!readFlvHeader(input, output)) return Extractor.RESULT_END_OF_INPUT
                STATE_SKIPPING_TO_TAG_HEADER -> skipToTagHeader(input)
                STATE_READING_TAG_HEADER -> if (!readTagHeader(input)) return Extractor.RESULT_END_OF_INPUT
                STATE_READING_TAG_DATA -> if (readTagData(input, output)) return Extractor.RESULT_CONTINUE
                else -> throw IllegalStateException("unexpected FLV parser state")
            }
        }
    }

    /** Reads the FLV header; returns false at the end of the input. */
    private fun readFlvHeader(
        input: ExtractorInput,
        output: ExtractorOutput,
    ): Boolean {
        if (!input.readFully(headerBuffer.data, 0, FLV_HEADER_SIZE, true)) {
            // The end of the stream was reached.
            return false
        }

        headerBuffer.setPosition(0)
        headerBuffer.skipBytes(4)
        val flags = headerBuffer.readUnsignedByte()
        val hasAudio = (flags and 0x04) != 0
        val hasVideo = (flags and 0x01) != 0
        if (hasAudio && audioReader == null) {
            audioReader = AudioTagPayloadReader(output.track(TAG_TYPE_AUDIO, C.TRACK_TYPE_AUDIO))
        }
        if (hasVideo && videoReader == null) {
            videoReader = VideoTagPayloadReader(output.track(TAG_TYPE_VIDEO, C.TRACK_TYPE_VIDEO))
        }
        output.endTracks()

        // Skip any additional content in the FLV header, plus the 4 byte previous tag size.
        bytesToNextTagHeader = headerBuffer.readInt() - FLV_HEADER_SIZE + 4
        state = STATE_SKIPPING_TO_TAG_HEADER
        return true
    }

    private fun skipToTagHeader(input: ExtractorInput) {
        input.skipFully(bytesToNextTagHeader)
        bytesToNextTagHeader = 0
        state = STATE_READING_TAG_HEADER
    }

    /** Reads a tag header; returns false at the end of the input. */
    private fun readTagHeader(input: ExtractorInput): Boolean {
        if (!input.readFully(tagHeaderBuffer.data, 0, FLV_TAG_HEADER_SIZE, true)) {
            // The end of the stream was reached.
            return false
        }

        tagHeaderBuffer.setPosition(0)
        tagType = tagHeaderBuffer.readUnsignedByte()
        tagDataSize = tagHeaderBuffer.readUnsignedInt24()
        val timestampLow = tagHeaderBuffer.readUnsignedInt24().toLong()
        // The extended byte is the top of a signed 32-bit value, as in Media3 (int shift, then widened).
        tagTimestampUs = ((tagHeaderBuffer.readUnsignedByte() shl 24).toLong() or timestampLow) * 1000L
        tagHeaderBuffer.skipBytes(3) // streamId
        state = STATE_READING_TAG_DATA
        return true
    }

    /** Reads the body of a tag; returns whether it was consumed by a reader (not skipped). */
    private fun readTagData(
        input: ExtractorInput,
        output: ExtractorOutput,
    ): Boolean {
        var wasConsumed = true
        var wasSampleOutput = false
        val timestampUs = getCurrentTimestampUs()
        val audioReader = audioReader
        val videoReader = videoReader
        if (tagType == TAG_TYPE_AUDIO && audioReader != null) {
            ensureReadyForMediaOutput(output)
            wasSampleOutput = audioReader.consume(prepareTagData(input), timestampUs)
        } else if (tagType == TAG_TYPE_VIDEO && videoReader != null) {
            ensureReadyForMediaOutput(output)
            wasSampleOutput = videoReader.consume(prepareTagData(input), timestampUs)
        } else if (tagType == TAG_TYPE_SCRIPT_DATA && !outputSeekMap) {
            wasSampleOutput = metadataReader.consume(prepareTagData(input), timestampUs)
            // Not in Media3: the video format carries onMetaData's frame rate.
            videoReader?.setMetadataVideoInfo(metadataReader.frameRate, metadataReader.width, metadataReader.height)
            val durationUs = metadataReader.durationUs
            if (durationUs != C.TIME_UNSET) {
                output.seekMap(
                    IndexSeekMap(
                        metadataReader.keyFrameTagPositions,
                        metadataReader.keyFrameTimesUs,
                        durationUs,
                    ),
                )
                outputSeekMap = true
            }
        } else {
            input.skipFully(tagDataSize)
            wasConsumed = false
        }
        if (!outputFirstSample && wasSampleOutput) {
            outputFirstSample = true
            mediaTagTimestampOffsetUs = if (metadataReader.durationUs == C.TIME_UNSET) -tagTimestampUs else 0
        }
        bytesToNextTagHeader = 4 // There's a 4 byte previous tag size before the next header.
        state = STATE_SKIPPING_TO_TAG_HEADER
        return wasConsumed
    }

    private fun prepareTagData(input: ExtractorInput): ParsableByteArray {
        if (tagDataSize > tagData.capacity()) {
            tagData.reset(ByteArray(maxOf(tagData.capacity() * 2, tagDataSize)), 0)
        } else {
            tagData.setPosition(0)
        }
        tagData.setLimit(tagDataSize)
        input.readFully(tagData.data, 0, tagDataSize)
        return tagData
    }

    private fun ensureReadyForMediaOutput(output: ExtractorOutput) {
        if (!outputSeekMap) {
            output.seekMap(SeekMap.Unseekable(C.TIME_UNSET))
            outputSeekMap = true
        }
    }

    private fun getCurrentTimestampUs(): Long =
        if (outputFirstSample) {
            mediaTagTimestampOffsetUs + tagTimestampUs
        } else if (metadataReader.durationUs == C.TIME_UNSET) {
            0
        } else {
            tagTimestampUs
        }

    private companion object {
        const val STATE_READING_FLV_HEADER = 1
        const val STATE_SKIPPING_TO_TAG_HEADER = 2
        const val STATE_READING_TAG_HEADER = 3
        const val STATE_READING_TAG_DATA = 4

        // Header sizes.
        const val FLV_HEADER_SIZE = 9
        const val FLV_TAG_HEADER_SIZE = 11

        // Tag types.
        const val TAG_TYPE_AUDIO = 8
        const val TAG_TYPE_VIDEO = 9
        const val TAG_TYPE_SCRIPT_DATA = 18

        // FLV container identifier.
        const val FLV_TAG = 0x00464c56
    }
}
