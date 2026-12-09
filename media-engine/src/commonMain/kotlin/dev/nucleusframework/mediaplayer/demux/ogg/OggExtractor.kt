// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.ogg.OggExtractor), Apache License 2.0.
// Left out: the ExtractorsFactory (DemuxerFormats instantiates it directly).
package dev.nucleusframework.mediaplayer.demux.ogg

import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.Extractor
import dev.nucleusframework.mediaplayer.demux.ExtractorInput
import dev.nucleusframework.mediaplayer.demux.ExtractorOutput
import dev.nucleusframework.mediaplayer.demux.ParsableByteArray
import dev.nucleusframework.mediaplayer.demux.ParserException
import dev.nucleusframework.mediaplayer.demux.PositionHolder

/**
 * Extracts data from the Ogg container format: one Vorbis, Opus or FLAC logical stream, read as a
 * single audio track (other Ogg streams, Theora included, are not recognised).
 */
internal class OggExtractor : Extractor {
    private var output: ExtractorOutput? = null
    private var streamReader: StreamReader? = null
    private var streamReaderInitialized = false

    override fun sniff(input: ExtractorInput): Boolean =
        try {
            sniffInternal(input)
        } catch (_: ParserException) {
            false
        }

    override fun init(output: ExtractorOutput) {
        this.output = output
    }

    override fun seek(
        position: Long,
        timeUs: Long,
    ) {
        streamReader?.seek(position, timeUs)
    }

    override fun release() {
        // Do nothing.
    }

    override fun read(
        input: ExtractorInput,
        seekPosition: PositionHolder,
    ): Int {
        // Check that init has been called.
        val output = checkNotNull(output)
        if (streamReader == null) {
            if (!sniffInternal(input)) {
                throw ParserException.createForMalformedContainer("Failed to determine bitstream type")
            }
            input.resetPeekPosition()
        }
        val streamReader = checkNotNull(streamReader)
        if (!streamReaderInitialized) {
            val trackOutput = output.track(0, C.TRACK_TYPE_AUDIO)
            output.endTracks()
            streamReader.init(output, trackOutput)
            streamReaderInitialized = true
        }
        return streamReader.read(input, seekPosition)
    }

    @Suppress("MagicNumber")
    private fun sniffInternal(input: ExtractorInput): Boolean {
        val header = OggPageHeader()
        if (!header.populate(input, quiet = true) || (header.type and 0x02) != 0x02) return false
        val length = minOf(header.bodySize, MAX_VERIFICATION_BYTES)
        val scratch = ParsableByteArray(length)
        input.peekFully(scratch.data, 0, length)
        streamReader =
            when {
                FlacReader.verifyBitstreamType(resetPosition(scratch)) -> FlacReader()
                VorbisReader.verifyBitstreamType(resetPosition(scratch)) -> VorbisReader()
                OpusReader.verifyBitstreamType(resetPosition(scratch)) -> OpusReader()
                else -> return false
            }
        return true
    }

    private companion object {
        const val MAX_VERIFICATION_BYTES = 8

        fun resetPosition(scratch: ParsableByteArray): ParsableByteArray {
            scratch.setPosition(0)
            return scratch
        }
    }
}
