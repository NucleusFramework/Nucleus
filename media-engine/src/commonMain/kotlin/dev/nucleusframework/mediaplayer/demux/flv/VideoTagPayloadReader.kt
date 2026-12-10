// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.flv.VideoTagPayloadReader),
// Apache License 2.0. Nothing left out. Added: the frame rate (and, when the SPS gives none, the
// picture size) of the script tag's onMetaData, which Media3 does not carry ([setMetadataVideoInfo]).
package dev.nucleusframework.mediaplayer.demux.flv

import dev.nucleusframework.mediaplayer.demux.AvcConfig
import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.CodecSpecificDataUtil
import dev.nucleusframework.mediaplayer.demux.Format
import dev.nucleusframework.mediaplayer.demux.MimeTypes
import dev.nucleusframework.mediaplayer.demux.ParsableByteArray
import dev.nucleusframework.mediaplayer.demux.ParserException
import dev.nucleusframework.mediaplayer.demux.TrackOutput

/** Parses video tags from an FLV stream and extracts H.264 NAL units. */
@Suppress("MagicNumber")
internal class VideoTagPayloadReader(
    output: TrackOutput,
) : TagPayloadReader(output) {
    // Temporary arrays.
    private val nalStartCode = ParsableByteArray(CodecSpecificDataUtil.NAL_START_CODE)
    private val nalLength = ParsableByteArray(4)
    private var nalUnitLengthFieldLength = 0

    // State variables.
    private var hasOutputFormat = false
    private var hasOutputKeyframe = false
    private var frameType = 0

    // onMetaData video values (not in Media3), and the format they were applied to.
    private var outputFormat: Format? = null
    private var metadataFrameRate = Format.NO_VALUE.toFloat()
    private var metadataWidth = Format.NO_VALUE
    private var metadataHeight = Format.NO_VALUE

    override fun seek() {
        hasOutputKeyframe = false
    }

    /**
     * The video values of the script tag's `onMetaData` ([Format.NO_VALUE] when absent): the frame
     * rate is applied, the size only when the SPS gave none. Outputs an updated format when the
     * sequence header was already parsed.
     */
    fun setMetadataVideoInfo(
        frameRate: Float,
        width: Int,
        height: Int,
    ) {
        metadataFrameRate = frameRate
        metadataWidth = width
        metadataHeight = height
        val format = outputFormat ?: return
        val updated = applyMetadataVideoInfo(format)
        if (updated !== format) {
            outputFormat = updated
            output.format(updated)
        }
    }

    override fun parseHeader(data: ParsableByteArray): Boolean {
        val header = data.readUnsignedByte()
        val frameType = (header shr 4) and 0x0F
        val videoCodec = header and 0x0F
        // Support just H.264 encoded content.
        if (videoCodec != VIDEO_CODEC_AVC) {
            throw ParserException.createForUnsupportedContainerFeature("Video format not supported: $videoCodec")
        }
        this.frameType = frameType
        return frameType != VIDEO_FRAME_VIDEO_INFO
    }

    override fun parsePayload(
        data: ParsableByteArray,
        timeUs: Long,
    ): Boolean {
        val packetType = data.readUnsignedByte()
        val compositionTimeMs = data.readInt24()

        val sampleTimeUs = timeUs + compositionTimeMs * 1000L
        // Parse the AVC sequence header in case this was not done before.
        if (packetType == AVC_PACKET_TYPE_SEQUENCE_HEADER && !hasOutputFormat) {
            val videoSequence = ParsableByteArray(ByteArray(data.bytesLeft()))
            data.readBytes(videoSequence.data, 0, data.bytesLeft())
            val avcConfig = AvcConfig.parse(videoSequence)
            nalUnitLengthFieldLength = avcConfig.nalUnitLengthFieldLength
            // Construct and output the format.
            val format =
                Format
                    .Builder()
                    .setContainerMimeType(MimeTypes.VIDEO_FLV)
                    .setSampleMimeType(MimeTypes.VIDEO_H264)
                    .setCodecs(avcConfig.codecs)
                    .setWidth(avcConfig.width)
                    .setHeight(avcConfig.height)
                    .setPixelWidthHeightRatio(avcConfig.pixelWidthHeightRatio)
                    .setInitializationData(avcConfig.initializationData)
                    .build()
            val withMetadata = applyMetadataVideoInfo(format)
            outputFormat = withMetadata
            output.format(withMetadata)
            hasOutputFormat = true
            return false
        } else if (packetType == AVC_PACKET_TYPE_AVC_NALU && hasOutputFormat) {
            val isKeyframe = frameType == VIDEO_FRAME_KEYFRAME
            if (!hasOutputKeyframe && !isKeyframe) {
                return false
            }
            // Zero the top three bytes of the array used to decode NAL unit lengths, in case they
            // are only 1 or 2 bytes long.
            val nalLengthData = nalLength.data
            nalLengthData[0] = 0
            nalLengthData[1] = 0
            nalLengthData[2] = 0
            val nalUnitLengthFieldLengthDiff = 4 - nalUnitLengthFieldLength
            // NAL units are length delimited, but the decoder requires start code delimited units.
            // Loop until the sample is written to the track output, replacing length delimiters
            // with start codes as they are encountered.
            var bytesWritten = 0
            while (data.bytesLeft() > 0) {
                // Read the NAL length to know where the next one starts.
                data.readBytes(nalLength.data, nalUnitLengthFieldLengthDiff, nalUnitLengthFieldLength)
                nalLength.setPosition(0)
                val bytesToWrite = nalLength.readUnsignedIntToInt()

                // Write a start code for the current NAL unit.
                nalStartCode.setPosition(0)
                output.sampleData(nalStartCode, 4)
                bytesWritten += 4

                // Write the payload of the NAL unit.
                output.sampleData(data, bytesToWrite)
                bytesWritten += bytesToWrite
            }
            output.sampleMetadata(sampleTimeUs, if (isKeyframe) C.BUFFER_FLAG_KEY_FRAME else 0, bytesWritten, 0, null)
            hasOutputKeyframe = true
            return true
        } else {
            return false
        }
    }

    /** [format] with the onMetaData values it lacks, or [format] itself when nothing changes. */
    private fun applyMetadataVideoInfo(format: Format): Format {
        val setFrameRate = metadataFrameRate > 0f && metadataFrameRate != format.frameRate
        val setSize =
            format.width == Format.NO_VALUE &&
                format.height == Format.NO_VALUE &&
                metadataWidth > 0 &&
                metadataHeight > 0
        if (!setFrameRate && !setSize) return format
        val builder = format.buildUpon()
        if (setFrameRate) builder.setFrameRate(metadataFrameRate)
        if (setSize) builder.setWidth(metadataWidth).setHeight(metadataHeight)
        return builder.build()
    }

    private companion object {
        // Video codec.
        const val VIDEO_CODEC_AVC = 7

        // Frame types.
        const val VIDEO_FRAME_KEYFRAME = 1
        const val VIDEO_FRAME_VIDEO_INFO = 5

        // Packet types.
        const val AVC_PACKET_TYPE_SEQUENCE_HEADER = 0
        const val AVC_PACKET_TYPE_AVC_NALU = 1
    }
}
