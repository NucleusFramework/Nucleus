// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.ogg.OpusReader), Apache License 2.0.
// Nothing left out.
package dev.nucleusframework.mediaplayer.demux.ogg

import dev.nucleusframework.mediaplayer.demux.Format
import dev.nucleusframework.mediaplayer.demux.MimeTypes
import dev.nucleusframework.mediaplayer.demux.ParsableByteArray

/** [StreamReader] of the Opus data of an Ogg stream. */
internal class OpusReader : StreamReader() {
    private var firstCommentHeaderSeen = false

    override fun reset(headerData: Boolean) {
        super.reset(headerData)
        if (headerData) firstCommentHeaderSeen = false
    }

    override fun preparePayload(packet: ParsableByteArray): Long =
        convertTimeToGranule(OpusUtil.getPacketDurationUs(packet.data))

    override fun readHeaders(
        packet: ParsableByteArray,
        position: Long,
        setupData: SetupData,
    ): Boolean {
        if (peekPacketStartsWith(packet, OPUS_ID_HEADER_SIGNATURE)) {
            val headerBytes = packet.data.copyOf(packet.limit())
            val channelCount = OpusUtil.getChannelCount(headerBytes)
            val initializationData = OpusUtil.buildInitializationData(headerBytes)
            if (setupData.format != null) {
                // A format already set means an ID header was already seen. Multiple ID headers are
                // not permitted by the Opus spec (RFC 7845, sections 3 and 5) but have been observed
                // in real files (google/ExoPlayer#10038), so all subsequent ones are ignored.
                return true
            }
            setupData.format =
                Format
                    .Builder()
                    .setContainerMimeType(MimeTypes.AUDIO_OGG)
                    .setSampleMimeType(MimeTypes.AUDIO_OPUS)
                    .setChannelCount(channelCount)
                    .setSampleRate(OpusUtil.SAMPLE_RATE)
                    .setInitializationData(initializationData)
                    .build()
            return true
        } else if (peekPacketStartsWith(packet, OPUS_COMMENT_HEADER_SIGNATURE)) {
            // The comment header comes immediately after the ID header (RFC 7845, section 3), so the
            // format is already populated.
            val format = checkNotNull(setupData.format)
            if (firstCommentHeaderSeen) {
                // Multiple comment headers are not permitted by the Opus spec but have been observed
                // in real files (google/ExoPlayer#10038), so all subsequent ones are ignored.
                return true
            }
            firstCommentHeaderSeen = true
            packet.skipBytes(OPUS_COMMENT_HEADER_SIGNATURE.size)
            val commentHeader =
                VorbisUtil.readVorbisCommentHeader(packet, hasMetadataHeader = false, hasFramingBit = false)
            val vorbisMetadata = VorbisUtil.parseVorbisComments(commentHeader.comments.toList()) ?: return true
            setupData.format =
                format
                    .buildUpon()
                    .setMetadata(vorbisMetadata.copyWithAppendedEntriesFrom(format.metadata))
                    .build()
            return true
        } else {
            // The ID header comes at the start of the file (RFC 7845, section 3), so the format is
            // already populated.
            checkNotNull(setupData.format)
            return false
        }
    }

    companion object {
        private val OPUS_ID_HEADER_SIGNATURE = "OpusHead".encodeToByteArray()
        private val OPUS_COMMENT_HEADER_SIGNATURE = "OpusTags".encodeToByteArray()

        /** Whether [data] starts with an Opus identification header. */
        fun verifyBitstreamType(data: ParsableByteArray): Boolean = peekPacketStartsWith(data, OPUS_ID_HEADER_SIGNATURE)

        /** Whether [packet] starts with [expectedPrefix]; its position is left unchanged. */
        private fun peekPacketStartsWith(
            packet: ParsableByteArray,
            expectedPrefix: ByteArray,
        ): Boolean {
            if (packet.bytesLeft() < expectedPrefix.size) return false
            val startPosition = packet.getPosition()
            val header = ByteArray(expectedPrefix.size)
            packet.readBytes(header, 0, expectedPrefix.size)
            packet.setPosition(startPosition)
            return header.contentEquals(expectedPrefix)
        }
    }
}
