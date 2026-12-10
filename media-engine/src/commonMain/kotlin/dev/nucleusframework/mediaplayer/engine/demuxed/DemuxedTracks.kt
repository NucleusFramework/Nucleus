@file:Suppress("MagicNumber")

package dev.nucleusframework.mediaplayer.engine.demuxed

import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.Format
import dev.nucleusframework.mediaplayer.demux.MimeTypes
import dev.nucleusframework.mediaplayer.demux.NalUnitUtil

/** Turns the demuxer's formats and samples into what a [SampleRenderer] decodes. */
internal object DemuxedTracks {
    /**
     * The video configuration of [format], from its first key frame [keyFrame] (VP9 keeps its
     * profile and bit depth there); null when the codec is not one [VideoCodec] lists.
     */
    fun videoConfig(
        format: Format,
        keyFrame: ByteArray,
    ): VideoTrackConfig? {
        val codec =
            when (format.sampleMimeType) {
                MimeTypes.VIDEO_H264 -> VideoCodec.H264
                MimeTypes.VIDEO_H265 -> VideoCodec.HEVC
                MimeTypes.VIDEO_VP8 -> VideoCodec.VP8
                MimeTypes.VIDEO_VP9 -> VideoCodec.VP9
                MimeTypes.VIDEO_AV1 -> VideoCodec.AV1
                MimeTypes.VIDEO_MP4V -> VideoCodec.MPEG4
                MimeTypes.VIDEO_MPEG2 -> VideoCodec.MPEG2
                MimeTypes.VIDEO_VC1 -> VideoCodec.VC1
                MimeTypes.VIDEO_WMV3 -> VideoCodec.WMV3
                else -> return null
            }
        val parameterSets =
            when (codec) {
                VideoCodec.H264, VideoCodec.HEVC ->
                    format.initializationData
                        .flatMap { data ->
                            NalUnitUtil.splitAnnexB(data).map { data.copyOfRange(it.first, it.last + 1) }
                        }.filter { it.isNotEmpty() }
                        .sortedBy { nalOrder(codec, it) }
                else -> emptyList()
            }
        val record =
            when (codec) {
                VideoCodec.VP9 -> Vp9.codecRecord(keyFrame)
                VideoCodec.AV1, VideoCodec.VC1, VideoCodec.WMV3 -> format.initializationData.firstOrNull()
                // Out of band when the container has it, else the headers in front of the key frame.
                VideoCodec.MPEG4 -> format.initializationData.firstOrNull() ?: headersBefore(keyFrame, MPEG4_VOP_START)
                VideoCodec.MPEG2 ->
                    format.initializationData.firstOrNull()
                        ?: headersBefore(keyFrame, MPEG2_PICTURE_START)
                else -> null
            }
        return VideoTrackConfig(codec, format.width, format.height, parameterSets, record)
    }

    /**
     * The bytes of [sample] before its first start code `00 00 01 <code>` (an MPEG-2 picture, an
     * MPEG-4 VOP): the sequence / VOL headers a key frame carries; null when it carries none.
     */
    private fun headersBefore(
        sample: ByteArray,
        code: Int,
    ): ByteArray? {
        for (i in 0 until sample.size - 3) {
            if (sample[i].toInt() == 0 &&
                sample[i + 1].toInt() == 0 &&
                sample[i + 2].toInt() == 1 &&
                (sample[i + 3].toInt() and 0xFF) == code
            ) {
                return if (i > 0) sample.copyOfRange(0, i) else null
            }
        }
        return null
    }

    private const val MPEG4_VOP_START = 0xB6
    private const val MPEG2_PICTURE_START = 0x00

    /** Parameter sets in the order decoders want them: VPS, SPS, PPS. */
    private fun nalOrder(
        codec: VideoCodec,
        nal: ByteArray,
    ): Int =
        if (codec == VideoCodec.H264) {
            when (nal[0].toInt() and 0x1F) {
                7 -> 0
                8 -> 1
                else -> 2
            }
        } else {
            when ((nal[0].toInt() shr 1) and 0x3F) {
                32 -> 0
                33 -> 1
                34 -> 2
                else -> 3
            }
        }

    /** The audio configuration of [format]; null when the codec is not one [AudioCodec] lists. */
    fun audioConfig(format: Format): AudioTrackConfig? {
        val init = format.initializationData
        var delay = 0
        val (codec, cookie) =
            when (format.sampleMimeType) {
                MimeTypes.AUDIO_AAC -> AudioCodec.AAC to init.firstOrNull()
                MimeTypes.AUDIO_MPEG -> AudioCodec.MP3 to null
                MimeTypes.AUDIO_OPUS -> {
                    val head = init.firstOrNull()
                    if (head != null && head.size >= OPUS_HEAD_MIN) {
                        delay =
                            (head[OPUS_PRESKIP].toInt() and 0xFF) or ((head[OPUS_PRESKIP + 1].toInt() and 0xFF) shl 8)
                    }
                    AudioCodec.OPUS to head
                }
                MimeTypes.AUDIO_FLAC -> AudioCodec.FLAC to init.firstOrNull()
                MimeTypes.AUDIO_VORBIS -> AudioCodec.VORBIS to xiphLaced(init)
                MimeTypes.AUDIO_AC3 -> AudioCodec.AC3 to null
                MimeTypes.AUDIO_E_AC3 -> AudioCodec.EAC3 to null
                MimeTypes.AUDIO_RAW ->
                    when (format.pcmEncoding) {
                        C.ENCODING_PCM_16BIT -> AudioCodec.PCM_S16LE to null
                        C.ENCODING_PCM_16BIT_BIG_ENDIAN -> AudioCodec.PCM_S16BE to null
                        C.ENCODING_PCM_24BIT -> AudioCodec.PCM_S24LE to null
                        C.ENCODING_PCM_FLOAT -> AudioCodec.PCM_F32LE to null
                        else -> return null
                    }
                else -> return null
            }
        if (format.sampleRate <= 0 || format.channelCount <= 0) return null
        return AudioTrackConfig(codec, format.sampleRate, format.channelCount, cookie, delay)
    }

    private fun xiphLaced(parts: List<ByteArray>): ByteArray? {
        if (parts.isEmpty()) return null
        val out = ArrayList<Byte>()
        out += (parts.size - 1).toByte()
        for (part in parts.dropLast(1)) {
            var n = part.size
            while (n >= 255) {
                out += 255.toByte()
                n -= 255
            }
            out += n.toByte()
        }
        parts.forEach { out.addAll(it.toList()) }
        return out.toByteArray()
    }

    /**
     * An H.264 / H.265 sample in Annex B (start codes, as the extractors write it) with 4-byte NAL
     * unit lengths instead; other samples as they are.
     */
    fun toLengthPrefixed(sample: ByteArray): ByteArray {
        val units = NalUnitUtil.splitAnnexB(sample)
        if (units.isEmpty()) return sample
        val out = ByteArray(units.sumOf { 4 + it.count() })
        var p = 0
        for (unit in units) {
            val n = unit.count()
            out[p] = (n ushr 24).toByte()
            out[p + 1] = (n ushr 16).toByte()
            out[p + 2] = (n ushr 8).toByte()
            out[p + 3] = n.toByte()
            sample.copyInto(out, p + 4, unit.first, unit.first + n)
            p += 4 + n
        }
        return out
    }

    private const val OPUS_HEAD_MIN = 19
    private const val OPUS_PRESKIP = 10
}

/** VP9's uncompressed frame header, enough to describe the stream to a decoder (`vpcC`). */
@Suppress("MagicNumber")
internal object Vp9 {
    /** A `vpcC` (VP Codec Configuration Box, version 1) for the stream whose key frame is [frame]. */
    fun codecRecord(frame: ByteArray): ByteArray {
        var profile = 0
        var bitDepth = 8
        var subsampling = 1 // 4:2:0, colocated
        var fullRange = 0
        runCatching {
            val bits =
                dev.nucleusframework.mediaplayer.demux
                    .ParsableBitArray(frame)
            if (bits.readBits(2) != 2) return@runCatching // frame_marker
            val low = bits.readBits(1)
            val high = bits.readBits(1)
            profile = (high shl 1) or low
            if (profile == 3) bits.skipBit()
            if (bits.readBit()) return@runCatching // show_existing_frame
            if (bits.readBits(1) != 0) return@runCatching // not a key frame
            bits.skipBits(2) // show_frame, error_resilient_mode
            if (bits.readBits(24) != 0x498342) return@runCatching
            if (profile >= 2) bitDepth = if (bits.readBit()) 12 else 10
            val colorSpace = bits.readBits(3)
            if (colorSpace != 7) { // not sRGB
                fullRange = bits.readBits(1)
                if (profile == 1 || profile == 3) {
                    val x = bits.readBits(1)
                    val y = bits.readBits(1)
                    subsampling =
                        if (x == 1 && y == 0) {
                            2
                        } else if (x == 0 && y == 0) {
                            3
                        } else {
                            1
                        }
                }
            } else {
                fullRange = 1
                subsampling = 3
            }
        }
        return byteArrayOf(
            1,
            0,
            0,
            0, // version 1, flags
            profile.toByte(),
            31, // level 3.1: a hint only
            ((bitDepth shl 4) or (subsampling shl 1) or fullRange).toByte(),
            2,
            2,
            2, // colour primaries, transfer, matrix: unspecified
            0,
            0, // no codec initialization data
        )
    }
}
