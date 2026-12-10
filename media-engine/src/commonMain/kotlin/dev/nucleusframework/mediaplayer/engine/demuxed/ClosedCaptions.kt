@file:Suppress("MagicNumber")

package dev.nucleusframework.mediaplayer.engine.demuxed

import dev.nucleusframework.mediaplayer.demux.NalUnitUtil
import dev.nucleusframework.mediaplayer.subtitle.Cea608Decoder
import dev.nucleusframework.mediaplayer.subtitle.Cea708Decoder
import dev.nucleusframework.mediaplayer.subtitle.SubtitleCue

/**
 * The CEA-608 / CEA-708 captions an H.264 or H.265 video carries in its SEI messages (ATSC A/53
 * `user_data_registered_itu_t_t35`, `GA94` `cc_data`), as Media3's `SeiReader` reads them.
 *
 * Samples arrive in decode order, ahead of playback; their `cc_data` is kept by presentation time
 * and fed to the decoders in that order as playback reaches it ([advance]), so B-frames do not
 * scramble the captions. Both decoders always run (CC1 and service 1); [cues] gives the one shown.
 */
internal class ClosedCaptions {
    /** A caption channel the video carries, once its first data arrived. */
    enum class Channel { CEA608, CEA708 }

    private val pending = ArrayList<Pair<Long, ByteArray>>() // by presentation time
    private var cea608 = Cea608Decoder(channel = 1)
    private var cea708 = Cea708Decoder(serviceNumber = 1)
    private var cea608UpdatedUs = UNSET

    /** The channels seen so far: the tracks to offer. */
    val channels: MutableSet<Channel> = linkedSetOf()

    /** Reads the `cc_data` of a video sample (Annex B) presented at [timeUs]. */
    fun onVideoSample(
        data: ByteArray,
        timeUs: Long,
        hevc: Boolean,
    ) {
        val ccData = extractCcData(data, hevc) ?: return
        var i = 0
        while (i + 2 < ccData.size) {
            val header = ccData[i].toInt()
            if (header and CC_VALID != 0) {
                val type = header and CC_TYPE_MASK
                // A pair of zero bytes (padding) does not reveal a channel.
                val payload = (ccData[i + 1].toInt() and 0x7F) or (ccData[i + 2].toInt() and 0x7F)
                when {
                    type == CC_TYPE_608_FIELD_1 && payload != 0 -> channels += Channel.CEA608
                    type == CC_TYPE_708_START -> channels += Channel.CEA708
                }
            }
            i += 3
        }
        val index = pending.indexOfFirst { it.first > timeUs }.let { if (it < 0) pending.size else it }
        pending.add(index, timeUs to ccData)
    }

    /** Feeds the decoders what is presented up to [nowUs]. */
    fun advance(nowUs: Long) {
        while (pending.isNotEmpty() && pending[0].first <= nowUs) {
            val (timeUs, ccData) = pending.removeAt(0)
            val timeMs = timeUs / 1_000
            var i = 0
            while (i + 2 < ccData.size) {
                val header = ccData[i].toInt()
                if (header and CC_VALID != 0 && header and CC_TYPE_MASK == CC_TYPE_608_FIELD_1) {
                    cea608.decode(ccData[i + 1].toInt(), ccData[i + 2].toInt())
                }
                i += 3
            }
            cea608.endSample(timeMs)
            cea708.decode(ccData, timeMs)
        }
        // Roll-up and paint-on captions left with no removal code (ANSI/CTA-608-E Annex C.9).
        val updated = cea608.lastCueUpdateMs
        if (updated != null) cea608UpdatedUs = updated * 1_000
        if (cea608UpdatedUs != UNSET && nowUs - cea608UpdatedUs > STUCK_CAPTION_US) {
            cea608.clearStuckCaptions()
            cea608UpdatedUs = UNSET
        }
    }

    /** What [channel] shows now (times 0: the session shows them as they are). */
    fun cues(channel: Channel): List<SubtitleCue> =
        when (channel) {
            Channel.CEA608 -> cea608.cues.map { SubtitleCue(0, 0, it.text, it.spans, it.layout) }
            Channel.CEA708 -> cea708.cues.map { it.toSubtitleCue(0, 0) }
        }

    /** After a seek: what was decoded or queued no longer applies. */
    fun flush() {
        pending.clear()
        cea608 = Cea608Decoder(channel = 1)
        cea708 = Cea708Decoder(serviceNumber = 1)
        cea608UpdatedUs = UNSET
    }

    internal companion object {
        private const val UNSET = Long.MIN_VALUE
        private const val STUCK_CAPTION_US = 16_000_000L
        private const val CC_VALID = 0x04
        private const val CC_TYPE_MASK = 0x03
        private const val CC_TYPE_608_FIELD_1 = 0
        private const val CC_TYPE_708_START = 3
        private const val NAL_H264_SEI = 6
        private const val NAL_HEVC_PREFIX_SEI = 39
        private const val SEI_USER_DATA_REGISTERED = 4
        private const val COUNTRY_USA = 0xB5
        private const val PROVIDER_ATSC = 0x31
        private const val USER_ID_GA94 = 0x47413934
        private const val USER_DATA_TYPE_CC = 3

        /** The `cc_data` triplets of every caption SEI message in [sample] (Annex B), or null. */
        fun extractCcData(
            sample: ByteArray,
            hevc: Boolean,
        ): ByteArray? {
            var out: ByteArray? = null
            for (range in NalUnitUtil.splitAnnexB(sample)) {
                val found = seiCcData(sample, range, hevc) ?: continue
                out = out?.plus(found) ?: found
            }
            return out
        }

        /** The caption `cc_data` of NAL unit [range] of [sample] when it is a SEI, or null. */
        private fun seiCcData(
            sample: ByteArray,
            range: IntRange,
            hevc: Boolean,
        ): ByteArray? {
            if (range.isEmpty()) return null
            val first = sample[range.first].toInt() and 0xFF
            val isSei =
                if (hevc) (first shr 1) and 0x3F == NAL_HEVC_PREFIX_SEI else first and 0x1F == NAL_H264_SEI
            val headerSize = if (hevc) 2 else 1
            if (!isSei || range.last + 1 - range.first <= headerSize) return null
            return readSeiMessages(unescape(sample, range.first + headerSize, range.last + 1))
        }

        /** The caption `cc_data` of the SEI messages in [rbsp]. */
        private fun readSeiMessages(rbsp: ByteArray): ByteArray? {
            var out: ByteArray? = null
            var p = 0
            // Stop at the RBSP trailing bits (0x80) or when a header no longer fits.
            while (rbsp.size - p > 1 && (rbsp[p].toInt() and 0xFF) != 0x80) {
                var type = 0
                while (p < rbsp.size && rbsp[p].toInt() and 0xFF == 0xFF) {
                    type += 255
                    p++
                }
                if (p >= rbsp.size) return out
                type += rbsp[p++].toInt() and 0xFF
                var size = 0
                while (p < rbsp.size && rbsp[p].toInt() and 0xFF == 0xFF) {
                    size += 255
                    p++
                }
                if (p >= rbsp.size) return out
                size += rbsp[p++].toInt() and 0xFF
                if (p + size > rbsp.size) return out
                if (type == SEI_USER_DATA_REGISTERED) {
                    val found = readCcData(rbsp, p, p + size)
                    if (found != null) out = out?.plus(found) ?: found
                }
                p += size
            }
            return out
        }

        /** `itu_t_t35` → ATSC `GA94` → `cc_data`: the `cc_count` triplets, or null. */
        private fun readCcData(
            b: ByteArray,
            start: Int,
            end: Int,
        ): ByteArray? {
            fun u8(i: Int) = b[i].toInt() and 0xFF
            if (end - start < 10) return null
            if (u8(start) != COUNTRY_USA) return null
            if ((u8(start + 1) shl 8 or u8(start + 2)) != PROVIDER_ATSC) return null
            val userId = (u8(start + 3) shl 24) or (u8(start + 4) shl 16) or (u8(start + 5) shl 8) or u8(start + 6)
            if (userId != USER_ID_GA94 || u8(start + 7) != USER_DATA_TYPE_CC) return null
            val flags = u8(start + 8)
            // process_cc_data_flag
            if (flags and 0x40 == 0) return null
            val count = flags and 0x1F
            val from = start + 10 // after the em_data byte
            val to = minOf(end, from + count * 3)
            return if (to <= from) null else b.copyOfRange(from, to)
        }

        /** Removes the emulation prevention bytes (`00 00 03`) of a NAL unit's payload. */
        private fun unescape(
            data: ByteArray,
            from: Int,
            to: Int,
        ): ByteArray {
            val out = ByteArray(to - from)
            var n = 0
            var zeros = 0
            for (i in from until to) {
                val v = data[i].toInt() and 0xFF
                if (zeros >= 2 && v == 3) {
                    zeros = 0
                    continue
                }
                zeros = if (v == 0) zeros + 1 else 0
                out[n++] = data[i]
            }
            return out.copyOf(n)
        }
    }
}
