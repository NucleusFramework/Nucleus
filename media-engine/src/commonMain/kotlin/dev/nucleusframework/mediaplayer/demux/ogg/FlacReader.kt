// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.ogg.FlacReader), Apache License 2.0.
// Nothing left out.
package dev.nucleusframework.mediaplayer.demux.ogg

import dev.nucleusframework.mediaplayer.demux.DemuxUtil
import dev.nucleusframework.mediaplayer.demux.ExtractorInput
import dev.nucleusframework.mediaplayer.demux.MimeTypes
import dev.nucleusframework.mediaplayer.demux.ParsableByteArray
import dev.nucleusframework.mediaplayer.demux.SeekMap

/** [StreamReader] of the FLAC data of an Ogg stream (https://xiph.org/flac/ogg_mapping.html). */
@Suppress("MagicNumber")
internal class FlacReader : StreamReader() {
    private var streamMetadata: FlacStreamMetadata? = null
    private var flacOggSeeker: FlacOggSeeker? = null

    override fun reset(headerData: Boolean) {
        super.reset(headerData)
        if (headerData) {
            streamMetadata = null
            flacOggSeeker = null
        }
    }

    override fun preparePayload(packet: ParsableByteArray): Long {
        if (!isAudioPacket(packet.data)) return -1
        return getFlacFrameBlockSize(packet).toLong()
    }

    override fun readHeaders(
        packet: ParsableByteArray,
        position: Long,
        setupData: SetupData,
    ): Boolean {
        val data = packet.data
        var streamMetadata = this.streamMetadata
        if (streamMetadata == null) {
            streamMetadata = FlacStreamMetadata(data, 17)
            this.streamMetadata = streamMetadata
            val metadata = data.copyOfRange(9, packet.limit())
            val format = streamMetadata.getFormat(metadata, id3Metadata = null)
            setupData.format = format.buildUpon().setContainerMimeType(MimeTypes.AUDIO_OGG).build()
            return true
        }
        if (data[0].toInt() and 0x7F == FlacConstants.METADATA_TYPE_SEEK_TABLE) {
            val seekTable = FlacMetadataReader.readSeekTableMetadataBlock(packet)
            streamMetadata = streamMetadata.copyWithSeekTable(seekTable)
            this.streamMetadata = streamMetadata
            flacOggSeeker = FlacOggSeeker(streamMetadata, seekTable)
            return true
        }
        if (isAudioPacket(data)) {
            flacOggSeeker?.let {
                it.setFirstFrameOffset(position)
                setupData.oggSeeker = it
            }
            checkNotNull(setupData.format)
            return false
        }
        return true
    }

    private fun getFlacFrameBlockSize(packet: ParsableByteArray): Int {
        val blockSizeKey = (packet.data[2].toInt() and 0xFF) shr 4
        if (blockSizeKey == 6 || blockSizeKey == 7) {
            // Skip the sample number.
            packet.skipBytes(FRAME_HEADER_SAMPLE_NUMBER_OFFSET)
            packet.readUtf8EncodedLong()
        }
        val result = FlacFrameReader.readFrameBlockSizeSamplesFromKey(packet, blockSizeKey)
        packet.setPosition(0)
        return result
    }

    /** Seeks through the FLAC seek table: directly, no bisection. */
    private class FlacOggSeeker(
        private val streamMetadata: FlacStreamMetadata,
        private val seekTable: FlacStreamMetadata.SeekTable,
    ) : OggSeeker {
        private var firstFrameOffset = -1L
        private var pendingSeekGranule = -1L

        fun setFirstFrameOffset(firstFrameOffset: Long) {
            this.firstFrameOffset = firstFrameOffset
        }

        override fun read(input: ExtractorInput): Long {
            if (pendingSeekGranule >= 0) {
                val result = -(pendingSeekGranule + 2)
                pendingSeekGranule = -1
                return result
            }
            return -1
        }

        override fun startSeek(targetGranule: Long) {
            val seekPointGranules = seekTable.pointSampleNumbers
            val index =
                DemuxUtil.binarySearchFloor(
                    seekPointGranules,
                    targetGranule,
                    inclusive = true,
                    stayInBounds = true,
                )
            pendingSeekGranule = seekPointGranules[index]
        }

        override fun createSeekMap(): SeekMap {
            check(firstFrameOffset != -1L)
            return FlacSeekTableSeekMap(streamMetadata, firstFrameOffset)
        }
    }

    companion object {
        private const val AUDIO_PACKET_TYPE: Byte = 0xFF.toByte()
        private const val FRAME_HEADER_SAMPLE_NUMBER_OFFSET = 4

        /** Whether [data] starts with the Ogg FLAC mapping header (0x7F, "FLAC"). */
        fun verifyBitstreamType(data: ParsableByteArray): Boolean =
            data.bytesLeft() >= 5 &&
                data.readUnsignedByte() == 0x7F &&
                // Packet type.
                data.readUnsignedInt() == 0x464C4143L // ASCII signature "FLAC".

        private fun isAudioPacket(data: ByteArray): Boolean = data[0] == AUDIO_PACKET_TYPE
    }
}
