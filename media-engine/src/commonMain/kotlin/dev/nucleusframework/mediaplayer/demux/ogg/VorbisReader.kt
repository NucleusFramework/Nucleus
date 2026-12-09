// Ported from AndroidX Media3 1.10.1 (androidx.media3.extractor.ogg.VorbisReader), Apache License 2.0.
// Nothing left out.
package dev.nucleusframework.mediaplayer.demux.ogg

import dev.nucleusframework.mediaplayer.demux.Format
import dev.nucleusframework.mediaplayer.demux.MimeTypes
import dev.nucleusframework.mediaplayer.demux.ParsableByteArray
import dev.nucleusframework.mediaplayer.demux.ParserException

/** [StreamReader] of the Vorbis data of an Ogg stream. */
@Suppress("MagicNumber")
internal class VorbisReader : StreamReader() {
    private var vorbisSetup: VorbisSetup? = null
    private var previousPacketBlockSize = 0
    private var seenFirstAudioPacket = false
    private var vorbisIdHeader: VorbisUtil.VorbisIdHeader? = null
    private var commentHeader: VorbisUtil.CommentHeader? = null

    override fun reset(headerData: Boolean) {
        super.reset(headerData)
        if (headerData) {
            vorbisSetup = null
            vorbisIdHeader = null
            commentHeader = null
        }
        previousPacketBlockSize = 0
        seenFirstAudioPacket = false
    }

    override fun onSeekEnd(currentGranule: Long) {
        super.onSeekEnd(currentGranule)
        seenFirstAudioPacket = currentGranule != 0L
        previousPacketBlockSize = vorbisIdHeader?.blockSize0 ?: 0
    }

    override fun preparePayload(packet: ParsableByteArray): Long {
        // If this is not an audio packet...
        if (packet.data[0].toInt() and 0x01 == 1) return -1
        // ... we need to decode the block size.
        val packetBlockSize = decodeBlockSize(packet.data[0], checkNotNull(vorbisSetup))
        // A packet contains samples produced from overlapping the previous and current frame data
        // (https://www.xiph.org/vorbis/doc/Vorbis_I_spec.html#x1-350001.3.2).
        val samplesInPacket = if (seenFirstAudioPacket) (packetBlockSize + previousPacketBlockSize) / 4 else 0
        // The codec expects the number of samples appended to the audio data.
        appendNumberOfSamples(packet, samplesInPacket.toLong())
        // Update the state for the next iteration.
        seenFirstAudioPacket = true
        previousPacketBlockSize = packetBlockSize
        return samplesInPacket.toLong()
    }

    override fun readHeaders(
        packet: ParsableByteArray,
        position: Long,
        setupData: SetupData,
    ): Boolean {
        if (vorbisSetup != null) {
            checkNotNull(setupData.format)
            return false
        }
        val vorbisSetup = readSetupHeaders(packet) ?: return true
        this.vorbisSetup = vorbisSetup
        val idHeader = vorbisSetup.idHeader
        val codecInitializationData = listOf(idHeader.data, vorbisSetup.setupHeaderData)
        val metadata = VorbisUtil.parseVorbisComments(vorbisSetup.commentHeader.comments.toList())
        setupData.format =
            Format
                .Builder()
                .setContainerMimeType(MimeTypes.AUDIO_OGG)
                .setSampleMimeType(MimeTypes.AUDIO_VORBIS)
                .setAverageBitrate(idHeader.bitrateNominal)
                .setPeakBitrate(idHeader.bitrateMaximum)
                .setChannelCount(idHeader.channels)
                .setSampleRate(idHeader.sampleRate)
                .setInitializationData(codecInitializationData)
                .setMetadata(metadata)
                .build()
        return true
    }

    /** Reads the identification, comment then setup header; null until the setup header was read. */
    fun readSetupHeaders(scratch: ParsableByteArray): VorbisSetup? {
        val vorbisIdHeader = this.vorbisIdHeader
        if (vorbisIdHeader == null) {
            this.vorbisIdHeader = VorbisUtil.readVorbisIdentificationHeader(scratch)
            return null
        }
        val commentHeader = this.commentHeader
        if (commentHeader == null) {
            this.commentHeader = VorbisUtil.readVorbisCommentHeader(scratch)
            return null
        }
        // The third packet contains the setup header, passed raw to the decoder as CSD buffer #2.
        val setupHeaderData = scratch.data.copyOf(scratch.limit())
        // Partially decode the setup header to get the modes.
        val modes = VorbisUtil.readVorbisModes(scratch, vorbisIdHeader.channels)
        // The ilog of the modes is needed for every packet, so it is computed once.
        val iLogModes = VorbisUtil.iLog(modes.size - 1)
        return VorbisSetup(vorbisIdHeader, commentHeader, setupHeaderData, modes, iLogModes)
    }

    /** Everything read from the Vorbis setup headers. */
    class VorbisSetup(
        val idHeader: VorbisUtil.VorbisIdHeader,
        val commentHeader: VorbisUtil.CommentHeader,
        val setupHeaderData: ByteArray,
        val modes: Array<VorbisUtil.Mode>,
        val iLogModes: Int,
    )

    companion object {
        /** Whether [data] starts with a Vorbis identification header. */
        fun verifyBitstreamType(data: ParsableByteArray): Boolean =
            try {
                VorbisUtil.verifyVorbisHeaderCapturePattern(0x01, data, true)
            } catch (_: ParserException) {
                false
            }

        /** Reads an int of [length] bits from [src], starting at bit [leastSignificantBitIndex]. */
        fun readBits(
            src: Byte,
            length: Int,
            leastSignificantBitIndex: Int,
        ): Int = (src.toInt() shr leastSignificantBitIndex) and (255 ushr (8 - length))

        /** Appends [packetSampleCount] to [buffer] as a little-endian int32, as the Vorbis decoder expects. */
        fun appendNumberOfSamples(
            buffer: ParsableByteArray,
            packetSampleCount: Long,
        ) {
            if (buffer.capacity() < buffer.limit() + 4) {
                buffer.reset(buffer.data.copyOf(buffer.limit() + 4))
            } else {
                buffer.setLimit(buffer.limit() + 4)
            }
            val data = buffer.data
            data[buffer.limit() - 4] = (packetSampleCount and 0xFF).toByte()
            data[buffer.limit() - 3] = ((packetSampleCount ushr 8) and 0xFF).toByte()
            data[buffer.limit() - 2] = ((packetSampleCount ushr 16) and 0xFF).toByte()
            data[buffer.limit() - 1] = ((packetSampleCount ushr 24) and 0xFF).toByte()
        }

        private fun decodeBlockSize(
            firstByteOfAudioPacket: Byte,
            vorbisSetup: VorbisSetup,
        ): Int {
            // Read the mode number (https://www.xiph.org/vorbis/doc/Vorbis_I_spec.html#x1-730004.3.1).
            val modeNumber = readBits(firstByteOfAudioPacket, vorbisSetup.iLogModes, 1)
            return if (!vorbisSetup.modes[modeNumber].blockFlag) {
                vorbisSetup.idHeader.blockSize0
            } else {
                vorbisSetup.idHeader.blockSize1
            }
        }
    }
}
