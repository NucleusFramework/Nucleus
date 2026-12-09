// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.flv.AudioTagPayloadReader),
// Apache License 2.0. Nothing left out (MP3, A-law, mu-law and AAC, as Media3).
package dev.nucleusframework.mediaplayer.demux.flv

import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.Format
import dev.nucleusframework.mediaplayer.demux.MimeTypes
import dev.nucleusframework.mediaplayer.demux.ParsableByteArray
import dev.nucleusframework.mediaplayer.demux.ParserException
import dev.nucleusframework.mediaplayer.demux.TrackOutput

/** Parses audio tags from an FLV stream and extracts AAC frames. */
@Suppress("MagicNumber")
internal class AudioTagPayloadReader(
    output: TrackOutput,
) : TagPayloadReader(output) {
    private var hasParsedAudioDataHeader = false
    private var hasOutputFormat = false
    private var audioFormat = 0

    override fun seek() = Unit

    override fun parseHeader(data: ParsableByteArray): Boolean {
        if (!hasParsedAudioDataHeader) {
            val header = data.readUnsignedByte()
            audioFormat = (header shr 4) and 0x0F
            if (audioFormat == AUDIO_FORMAT_MP3) {
                val sampleRateIndex = (header shr 2) and 0x03
                val sampleRate = AUDIO_SAMPLING_RATE_TABLE[sampleRateIndex]
                val format =
                    Format
                        .Builder()
                        .setContainerMimeType(MimeTypes.VIDEO_FLV)
                        .setSampleMimeType(MimeTypes.AUDIO_MPEG)
                        .setChannelCount(1)
                        .setSampleRate(sampleRate)
                        .build()
                output.format(format)
                hasOutputFormat = true
            } else if (audioFormat == AUDIO_FORMAT_ALAW || audioFormat == AUDIO_FORMAT_ULAW) {
                val mimeType = if (audioFormat == AUDIO_FORMAT_ALAW) MimeTypes.AUDIO_ALAW else MimeTypes.AUDIO_MLAW
                val format =
                    Format
                        .Builder()
                        .setContainerMimeType(MimeTypes.VIDEO_FLV)
                        .setSampleMimeType(mimeType)
                        .setChannelCount(1)
                        .setSampleRate(8000)
                        .build()
                output.format(format)
                hasOutputFormat = true
            } else if (audioFormat != AUDIO_FORMAT_AAC) {
                throw ParserException.createForUnsupportedContainerFeature("Audio format not supported: $audioFormat")
            }
            hasParsedAudioDataHeader = true
        } else {
            // Skip header if it was parsed previously.
            data.skipBytes(1)
        }
        return true
    }

    override fun parsePayload(
        data: ParsableByteArray,
        timeUs: Long,
    ): Boolean {
        if (audioFormat == AUDIO_FORMAT_MP3) {
            val sampleSize = data.bytesLeft()
            output.sampleData(data, sampleSize)
            output.sampleMetadata(timeUs, C.BUFFER_FLAG_KEY_FRAME, sampleSize, 0, null)
            return true
        }
        val packetType = data.readUnsignedByte()
        return if (packetType == AAC_PACKET_TYPE_SEQUENCE_HEADER && !hasOutputFormat) {
            // Parse the sequence header.
            val audioSpecificConfig = ByteArray(data.bytesLeft())
            data.readBytes(audioSpecificConfig, 0, audioSpecificConfig.size)
            val aacConfig = AacUtil.parseAudioSpecificConfig(audioSpecificConfig)
            val format =
                Format
                    .Builder()
                    .setContainerMimeType(MimeTypes.VIDEO_FLV)
                    .setSampleMimeType(MimeTypes.AUDIO_AAC)
                    .setCodecs(aacConfig.codecs)
                    .setChannelCount(aacConfig.channelCount)
                    .setSampleRate(aacConfig.sampleRateHz)
                    .setInitializationData(listOf(audioSpecificConfig))
                    .build()
            output.format(format)
            hasOutputFormat = true
            false
        } else if (audioFormat != AUDIO_FORMAT_AAC || packetType == AAC_PACKET_TYPE_AAC_RAW) {
            val sampleSize = data.bytesLeft()
            output.sampleData(data, sampleSize)
            output.sampleMetadata(timeUs, C.BUFFER_FLAG_KEY_FRAME, sampleSize, 0, null)
            true
        } else {
            false
        }
    }

    private companion object {
        const val AUDIO_FORMAT_MP3 = 2
        const val AUDIO_FORMAT_ALAW = 7
        const val AUDIO_FORMAT_ULAW = 8
        const val AUDIO_FORMAT_AAC = 10

        const val AAC_PACKET_TYPE_SEQUENCE_HEADER = 0
        const val AAC_PACKET_TYPE_AAC_RAW = 1

        val AUDIO_SAMPLING_RATE_TABLE = intArrayOf(5512, 11025, 22050, 44100)
    }
}
