@file:Suppress("MagicNumber", "TooManyFunctions") // box layouts; one builder per box kind

package dev.nucleusframework.mediaplayer.engine.demuxed

import dev.nucleusframework.mediaplayer.demux.Format
import dev.nucleusframework.mediaplayer.demux.MimeTypes

/**
 * Writes one track as fragmented MP4 (ISO/IEC 14496-12), the form MSE takes on every browser:
 * an init segment ([init]) then `moof` + `mdat` fragments ([fragment]). Times are microseconds
 * (the track's timescale is 1 000 000). Used by the web to play containers the browser refuses
 * (Matroska, FLV) through MSE, as flv.js and mpegts.js do.
 */
internal class Fmp4Writer private constructor(
    /** The MSE type of this track, e.g. `video/mp4; codecs="avc1.64001f"`. */
    val mimeType: String,
    private val video: Boolean,
    private val sampleEntry: ByteArray,
    private val width: Int,
    private val height: Int,
) {
    private var sequence = 0

    /** One sample of a fragment. */
    class Sample(
        val data: ByteArray,
        /** Decode time. */
        val decodeUs: Long,
        /** Presentation time. */
        val presentationUs: Long,
        val durationUs: Long,
        val keyFrame: Boolean,
    )

    /** `ftyp` + `moov` for this track (track id 1). */
    fun init(): ByteArray {
        val stbl =
            box(
                "stbl",
                box("stsd", fullHeader(0, 0) + u32(1) + sampleEntry),
                box("stts", fullHeader(0, 0) + u32(0)),
                box("stsc", fullHeader(0, 0) + u32(0)),
                box("stsz", fullHeader(0, 0) + u32(0) + u32(0)),
                box("stco", fullHeader(0, 0) + u32(0)),
            )
        val mediaHeader =
            if (video) {
                box("vmhd", fullHeader(0, 1) + ByteArray(8))
            } else {
                box("smhd", fullHeader(0, 0) + ByteArray(4))
            }
        val dinf = box("dinf", box("dref", fullHeader(0, 0) + u32(1) + box("url ", fullHeader(0, 1))))
        val mdia =
            box(
                "mdia",
                box("mdhd", fullHeader(0, 0) + u32(0) + u32(0) + u32(TIMESCALE) + u32(0) + u16(0x55C4) + u16(0)),
                box(
                    "hdlr",
                    fullHeader(0, 0) + u32(0) + (if (video) "vide" else "soun").encodeToByteArray() + ByteArray(12) +
                        (if (video) "Video" else "Sound").encodeToByteArray() + byteArrayOf(0),
                ),
                box("minf", mediaHeader, dinf, stbl),
            )
        val tkhd =
            box(
                "tkhd",
                fullHeader(0, 3) + u32(0) + u32(0) + u32(TRACK_ID) + u32(0) + u32(0) + ByteArray(8) + u16(0) + u16(0) +
                    u16(if (video) 0 else 0x0100) + u16(0) + MATRIX + u32(width shl 16) + u32(height shl 16),
            )
        val moov =
            box(
                "moov",
                box(
                    "mvhd",
                    fullHeader(0, 0) + u32(0) + u32(0) + u32(TIMESCALE) + u32(0) + u32(0x00010000) + u16(0x0100) +
                        ByteArray(10) + MATRIX + ByteArray(24) + u32(TRACK_ID + 1),
                ),
                box("trak", tkhd, mdia),
                box("mvex", box("trex", fullHeader(0, 0) + u32(TRACK_ID) + u32(1) + u32(0) + u32(0) + u32(0))),
            )
        return box("ftyp", "isom".encodeToByteArray() + u32(0x200) + "isomiso6mp41".encodeToByteArray()) + moov
    }

    /** One `moof` + `mdat` holding [samples], in decode order. */
    fun fragment(samples: List<Sample>): ByteArray {
        require(samples.isNotEmpty())
        sequence++
        val entries = ByteArray(samples.size * TRUN_ENTRY)
        var p = 0
        for (s in samples) {
            p = put32(entries, p, s.durationUs.toInt())
            p = put32(entries, p, s.data.size)
            p = put32(entries, p, if (s.keyFrame) FLAGS_SYNC else FLAGS_NON_SYNC)
            p = put32(entries, p, (s.presentationUs - s.decodeUs).toInt())
        }
        // trun: data offset, duration, size, flags, composition offset (signed: version 1).
        val trunFlags = 0x000001 or 0x000100 or 0x000200 or 0x000400 or 0x000800
        val traf =
            { dataOffset: Int ->
                box(
                    "traf",
                    box("tfhd", fullHeader(0, 0x020000) + u32(TRACK_ID)),
                    box("tfdt", fullHeader(1, 0) + u64(samples[0].decodeUs)),
                    box("trun", fullHeader(1, trunFlags) + u32(samples.size) + u32(dataOffset) + entries),
                )
            }
        val moofSize = 8 + box("mfhd", fullHeader(0, 0) + u32(sequence)).size + traf(0).size
        val moof = box("moof", box("mfhd", fullHeader(0, 0) + u32(sequence)), traf(moofSize + 8))
        val payload = samples.sumOf { it.data.size }
        val mdat = ByteArray(8 + payload)
        put32(mdat, 0, mdat.size)
        "mdat".encodeToByteArray().copyInto(mdat, 4)
        var at = 8
        for (s in samples) {
            s.data.copyInto(mdat, at)
            at += s.data.size
        }
        return moof + mdat
    }

    internal companion object {
        const val TIMESCALE = 1_000_000
        private const val TRACK_ID = 1
        private const val TRUN_ENTRY = 16
        private const val FLAGS_SYNC = 0x02000000
        private const val FLAGS_NON_SYNC = 0x01010000
        private val MATRIX =
            u32(0x00010000) + u32(0) + u32(0) + u32(0) + u32(0x00010000) + u32(0) + u32(0) + u32(0) + u32(0x40000000)

        /**
         * The writer of a video track, or null with no MSE form for its codec here (H.264, VP9 and
         * AV1 are written; HEVC and VP8 are not).
         */
        fun video(
            format: Format,
            keyFrame: ByteArray,
        ): Fmp4Writer? {
            val config = DemuxedTracks.videoConfig(format, keyFrame) ?: return null
            val w = format.width.coerceAtLeast(0)
            val h = format.height.coerceAtLeast(0)
            return when (config.codec) {
                VideoCodec.H264 -> {
                    val sps = config.parameterSets.firstOrNull { (it[0].toInt() and 0x1F) == 7 } ?: return null
                    val pps = config.parameterSets.filter { (it[0].toInt() and 0x1F) == 8 }
                    if (sps.size < 4) return null
                    val avcC =
                        byteArrayOf(1, sps[1], sps[2], sps[3], 0xFF.toByte(), (0xE0 or 1).toByte()) +
                            u16(sps.size) + sps + byteArrayOf(pps.size.toByte()) +
                            pps.fold(ByteArray(0)) { acc, p -> acc + u16(p.size) + p }
                    val codec = "avc1." + hex2(sps[1]) + hex2(sps[2]) + hex2(sps[3])
                    Fmp4Writer(
                        "video/mp4; codecs=\"$codec\"",
                        true,
                        visualEntry("avc1", w, h, box("avcC", avcC)),
                        w,
                        h,
                    )
                }
                VideoCodec.VP9 -> {
                    val vpcC = config.codecRecord ?: return null
                    // vpcC (version 1): profile, level, bitDepth(4) | chroma(3) | range(1), …
                    val profile = vpcC.getOrNull(4)?.toInt()?.and(0xFF) ?: 0
                    val level = (vpcC.getOrNull(5)?.toInt()?.and(0xFF) ?: 10).let { if (it == 0) 10 else it }
                    val depth = (vpcC.getOrNull(6)?.toInt()?.and(0xFF) ?: 0x80) shr 4
                    val codec =
                        "vp09." + listOf(profile, level, depth).joinToString(".") { it.toString().padStart(2, '0') }
                    Fmp4Writer("video/mp4; codecs=\"$codec\"", true, visualEntry("vp09", w, h, box("vpcC", vpcC)), w, h)
                }
                VideoCodec.AV1 -> {
                    val av1C = config.codecRecord ?: return null
                    if (av1C.size < 4) return null
                    val profile = (av1C[1].toInt() and 0xE0) shr 5
                    val level = av1C[1].toInt() and 0x1F
                    val tier = if (av1C[2].toInt() and 0x80 != 0) "H" else "M"
                    val highDepth = av1C[2].toInt() and 0x40 != 0
                    val twelve = av1C[2].toInt() and 0x20 != 0
                    val depth =
                        if (twelve) {
                            12
                        } else if (highDepth) {
                            10
                        } else {
                            8
                        }
                    val codec = "av01.$profile.${level.toString().padStart(
                        2,
                        '0',
                    )}$tier.${depth.toString().padStart(2, '0')}"
                    Fmp4Writer("video/mp4; codecs=\"$codec\"", true, visualEntry("av01", w, h, box("av1C", av1C)), w, h)
                }
                // HEVC, VP8, MPEG-4 Part 2, MPEG-2, VC-1: no sample entry written for them.
                else -> null
            }
        }

        /** The writer of an audio track, or null with no MSE form for its codec (AAC, MP3, Opus, FLAC). */
        fun audio(format: Format): Fmp4Writer? {
            val config = DemuxedTracks.audioConfig(format) ?: return null
            val channels = config.channels
            val rate = config.sampleRate
            return when (config.codec) {
                AudioCodec.AAC -> {
                    val asc = config.magicCookie ?: return null
                    val objectType = (asc.firstOrNull()?.toInt()?.and(0xFF) ?: 0x10) shr 3
                    val esds = box("esds", fullHeader(0, 0) + esDescriptor(0x40, asc))
                    Fmp4Writer(
                        "audio/mp4; codecs=\"mp4a.40.${if (objectType == 0) 2 else objectType}\"",
                        false,
                        audioEntry("mp4a", channels, rate, esds),
                        0,
                        0,
                    )
                }
                AudioCodec.MP3 -> {
                    val esds = box("esds", fullHeader(0, 0) + esDescriptor(0x6B, null))
                    Fmp4Writer("audio/mp4; codecs=\"mp4a.6B\"", false, audioEntry("mp4a", channels, rate, esds), 0, 0)
                }
                AudioCodec.OPUS -> {
                    val head = config.magicCookie ?: return null
                    if (head.size < 19) return null

                    // OpusHead (little endian) → dOps (big endian): version 0, the same fields.
                    fun le16(i: Int) = (head[i].toInt() and 0xFF) or ((head[i + 1].toInt() and 0xFF) shl 8)

                    fun le32(i: Int) = le16(i) or (le16(i + 2) shl 16)
                    val dOps =
                        byteArrayOf(0, head[9]) + u16(le16(10)) + u32(le32(12)) + u16(le16(16)) +
                            head.copyOfRange(18, head.size)
                    Fmp4Writer(
                        "audio/mp4; codecs=\"opus\"",
                        false,
                        audioEntry("Opus", channels, OPUS_RATE, box("dOps", dOps)),
                        0,
                        0,
                    )
                }
                AudioCodec.FLAC -> {
                    val cookie = config.magicCookie ?: return null
                    // dfLa holds metadata blocks after the `fLaC` marker: STREAMINFO alone, flagged last.
                    val start = if (cookie.size > 4 && cookie.copyOfRange(0, 4).decodeToString() == "fLaC") 4 else 0
                    if (cookie.size < start + STREAMINFO_BLOCK) return null
                    val dfLa = cookie.copyOfRange(start, start + STREAMINFO_BLOCK)
                    dfLa[0] = (dfLa[0].toInt() or 0x80).toByte()
                    Fmp4Writer(
                        "audio/mp4; codecs=\"flac\"",
                        false,
                        audioEntry("fLaC", channels, rate, box("dfLa", fullHeader(0, 0) + dfLa)),
                        0,
                        0,
                    )
                }
                else -> null
            }
        }

        /** Whether [format]'s sample MIME type is one [video] / [audio] can write. */
        fun writes(format: Format): Boolean =
            format.sampleMimeType in
                setOf(
                    MimeTypes.VIDEO_H264,
                    MimeTypes.VIDEO_VP9,
                    MimeTypes.VIDEO_AV1,
                    MimeTypes.AUDIO_AAC,
                    MimeTypes.AUDIO_MPEG,
                    MimeTypes.AUDIO_OPUS,
                    MimeTypes.AUDIO_FLAC,
                )

        private const val OPUS_RATE = 48_000
        private const val STREAMINFO_BLOCK = 4 + 34

        private fun visualEntry(
            type: String,
            width: Int,
            height: Int,
            config: ByteArray,
        ): ByteArray =
            box(
                type,
                ByteArray(6) + u16(1) + ByteArray(16) + u16(width) + u16(height) + u32(0x00480000) + u32(0x00480000) +
                    u32(0) + u16(1) + ByteArray(32) + u16(0x0018) + u16(0xFFFF) + config,
            )

        private fun audioEntry(
            type: String,
            channels: Int,
            rate: Int,
            config: ByteArray,
        ): ByteArray =
            box(
                type,
                ByteArray(6) + u16(1) + ByteArray(8) + u16(channels) + u16(16) + u16(0) + u16(0) +
                    u32((if (rate > 0xFFFF) 0 else rate) shl 16) + config,
            )

        /** An ES_Descriptor with a DecoderConfigDescriptor of [objectType] and its specific info. */
        private fun esDescriptor(
            objectType: Int,
            specific: ByteArray?,
        ): ByteArray {
            val dsi = specific?.let { descriptor(0x05, it) } ?: ByteArray(0)
            val decoderConfig =
                descriptor(
                    0x04,
                    byteArrayOf(objectType.toByte(), 0x15) + byteArrayOf(0, 0, 0) + u32(0) + u32(0) + dsi,
                )
            val sl = descriptor(0x06, byteArrayOf(0x02))
            return descriptor(0x03, u16(TRACK_ID) + byteArrayOf(0) + decoderConfig + sl)
        }

        private fun descriptor(
            tag: Int,
            body: ByteArray,
        ): ByteArray {
            val n = body.size
            return byteArrayOf(
                tag.toByte(),
                (0x80 or ((n shr 21) and 0x7F)).toByte(),
                (0x80 or ((n shr 14) and 0x7F)).toByte(),
                (0x80 or ((n shr 7) and 0x7F)).toByte(),
                (n and 0x7F).toByte(),
            ) + body
        }

        fun box(
            type: String,
            vararg children: ByteArray,
        ): ByteArray {
            val size = 8 + children.sumOf { it.size }
            val out = ByteArray(size)
            put32(out, 0, size)
            type.encodeToByteArray().copyInto(out, 4)
            var at = 8
            for (c in children) {
                c.copyInto(out, at)
                at += c.size
            }
            return out
        }

        private fun fullHeader(
            version: Int,
            flags: Int,
        ): ByteArray = byteArrayOf(version.toByte(), (flags shr 16).toByte(), (flags shr 8).toByte(), flags.toByte())

        private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())

        private fun u32(v: Int) = ByteArray(4).also { put32(it, 0, v) }

        private fun u64(v: Long) = u32((v ushr 32).toInt()) + u32(v.toInt())

        private fun put32(
            out: ByteArray,
            at: Int,
            v: Int,
        ): Int {
            out[at] = (v shr 24).toByte()
            out[at + 1] = (v shr 16).toByte()
            out[at + 2] = (v shr 8).toByte()
            out[at + 3] = v.toByte()
            return at + 4
        }

        private fun hex2(b: Byte): String = (b.toInt() and 0xFF).toString(16).padStart(2, '0')
    }
}
