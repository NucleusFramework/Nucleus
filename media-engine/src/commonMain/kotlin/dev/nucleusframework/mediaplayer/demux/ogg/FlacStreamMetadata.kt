// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.FlacStreamMetadata), Apache License 2.0.
// Left out: the native-code constructor and the picture-frame copy (unused by Ogg); Vorbis comments
// are kept as VorbisComment entries.
package dev.nucleusframework.mediaplayer.demux.ogg

import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.DemuxUtil
import dev.nucleusframework.mediaplayer.demux.Format
import dev.nucleusframework.mediaplayer.demux.Metadata
import dev.nucleusframework.mediaplayer.demux.MimeTypes
import dev.nucleusframework.mediaplayer.demux.ParsableBitArray

/** Holds the metadata of a FLAC stream (https://xiph.org/flac/format.html#metadata_block_streaminfo). */
@Suppress("MagicNumber", "LongParameterList")
internal class FlacStreamMetadata private constructor(
    val minBlockSizeSamples: Int,
    val maxBlockSizeSamples: Int,
    val minFrameSize: Int,
    val maxFrameSize: Int,
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val totalSamples: Long,
    val seekTable: SeekTable?,
    private val metadata: Metadata?,
) {
    /** A FLAC seek table (https://xiph.org/flac/format.html#metadata_block_seektable). */
    class SeekTable(
        val pointSampleNumbers: LongArray,
        val pointOffsets: LongArray,
    )

    val sampleRateLookupKey: Int = getSampleRateLookupKey(sampleRate)
    val bitsPerSampleLookupKey: Int = getBitsPerSampleLookupKey(bitsPerSample)

    val maxDecodedFrameSize: Int get() = maxBlockSizeSamples * channels * (bitsPerSample / 8)

    val decodedBitrate: Int get() = bitsPerSample * sampleRate * channels

    /** The duration in microseconds, or [C.TIME_UNSET] when the total sample count is unknown. */
    val durationUs: Long get() =
        if (totalSamples ==
            0L
        ) {
            C.TIME_UNSET
        } else {
            totalSamples * C.MICROS_PER_SECOND / sampleRate
        }

    /** The number of the sample at [timeUs], within the stream. */
    fun getSampleNumber(timeUs: Long): Long {
        val sampleNumber = (timeUs * sampleRate) / C.MICROS_PER_SECOND
        return DemuxUtil.constrainValue(sampleNumber, 0, totalSamples - 1)
    }

    /** An approximation of the bytes per frame. */
    val approxBytesPerFrame: Long
        get() =
            if (maxFrameSize > 0) {
                (maxFrameSize.toLong() + minFrameSize) / 2 + 1
            } else {
                // The stream's block size if it is a known fixed block-size stream, else FLAC's default of 4096.
                val blockSizeSamples =
                    if (minBlockSizeSamples == maxBlockSizeSamples &&
                        minBlockSizeSamples > 0
                    ) {
                        minBlockSizeSamples.toLong()
                    } else {
                        4096L
                    }
                (blockSizeSamples * channels * bitsPerSample) / 8 + 64
            }

    /**
     * The format of the stream. [streamMarkerAndInfoBlock] (the stream marker, then the STREAMINFO
     * block with its header) becomes the initialization data, its last-metadata-block flag set.
     */
    fun getFormat(
        streamMarkerAndInfoBlock: ByteArray,
        id3Metadata: Metadata?,
    ): Format {
        // Set the last metadata block flag, ignore the other blocks.
        streamMarkerAndInfoBlock[4] = 0x80.toByte()
        val maxInputSize = if (maxFrameSize > 0) maxFrameSize else Format.NO_VALUE
        return Format
            .Builder()
            .setSampleMimeType(MimeTypes.AUDIO_FLAC)
            .setMaxInputSize(maxInputSize)
            .setChannelCount(channels)
            .setSampleRate(sampleRate)
            .setPcmEncoding(DemuxUtil.getPcmEncoding(bitsPerSample))
            .setInitializationData(listOf(streamMarkerAndInfoBlock))
            .setMetadata(getMetadataCopyWithAppendedEntriesFrom(id3Metadata))
            .build()
    }

    /** This stream's metadata with [other]'s entries appended. */
    fun getMetadataCopyWithAppendedEntriesFrom(other: Metadata?): Metadata? =
        metadata?.copyWithAppendedEntriesFrom(other) ?: other

    fun copyWithSeekTable(seekTable: SeekTable?): FlacStreamMetadata =
        FlacStreamMetadata(
            minBlockSizeSamples,
            maxBlockSizeSamples,
            minFrameSize,
            maxFrameSize,
            sampleRate,
            channels,
            bitsPerSample,
            totalSamples,
            seekTable,
            metadata,
        )

    fun copyWithVorbisComments(vorbisComments: List<String>): FlacStreamMetadata =
        FlacStreamMetadata(
            minBlockSizeSamples,
            maxBlockSizeSamples,
            minFrameSize,
            maxFrameSize,
            sampleRate,
            channels,
            bitsPerSample,
            totalSamples,
            seekTable,
            getMetadataCopyWithAppendedEntriesFrom(VorbisUtil.parseVorbisComments(vorbisComments)),
        )

    companion object {
        /** Indicates that a value is not in the corresponding lookup table. */
        const val NOT_IN_LOOKUP_TABLE = -1

        /** Parses a STREAMINFO block body from [data] at [offset]. */
        operator fun invoke(
            data: ByteArray,
            offset: Int,
        ): FlacStreamMetadata {
            val scratch = ParsableBitArray(data)
            scratch.setPosition(offset * 8)
            val minBlockSizeSamples = scratch.readBits(16)
            val maxBlockSizeSamples = scratch.readBits(16)
            val minFrameSize = scratch.readBits(24)
            val maxFrameSize = scratch.readBits(24)
            val sampleRate = scratch.readBits(20)
            val channels = scratch.readBits(3) + 1
            val bitsPerSample = scratch.readBits(5) + 1
            val totalSamples = scratch.readBitsToLong(36)
            return FlacStreamMetadata(
                minBlockSizeSamples,
                maxBlockSizeSamples,
                minFrameSize,
                maxFrameSize,
                sampleRate,
                channels,
                bitsPerSample,
                totalSamples,
                seekTable = null,
                metadata = null,
            )
        }

        private fun getSampleRateLookupKey(sampleRate: Int): Int =
            when (sampleRate) {
                88200 -> 1
                176400 -> 2
                192000 -> 3
                8000 -> 4
                16000 -> 5
                22050 -> 6
                24000 -> 7
                32000 -> 8
                44100 -> 9
                48000 -> 10
                96000 -> 11
                else -> NOT_IN_LOOKUP_TABLE
            }

        private fun getBitsPerSampleLookupKey(bitsPerSample: Int): Int =
            when (bitsPerSample) {
                8 -> 1
                12 -> 2
                16 -> 4
                20 -> 5
                24 -> 6
                32 -> 7
                else -> NOT_IN_LOOKUP_TABLE
            }
    }
}
