package dev.nucleusframework.mediaplayer.engine.demuxed

import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.Format
import dev.nucleusframework.mediaplayer.demux.MimeTypes
import dev.nucleusframework.mediaplayer.demux.mkv.MatroskaText
import dev.nucleusframework.mediaplayer.subtitle.PgsParser
import dev.nucleusframework.mediaplayer.subtitle.SsaParser
import dev.nucleusframework.mediaplayer.subtitle.SubtitleCue

/**
 * Decodes the samples of one demuxed subtitle track into cues: SSA / ASS through [SsaParser]
 * with the track's script header (styles, play resolution), PGS through [PgsParser], SubRip and
 * WebVTT as plain text.
 */
internal class DemuxedText(
    format: Format,
) {
    private val mime = format.sampleMimeType.orEmpty()

    // The script header (`[Script Info]`, styles) Matroska keeps in CodecPrivate, then an
    // `[Events]` section in the layout Media3 writes each sample in.
    private val ssaHeader: String? =
        if (mime == MimeTypes.TEXT_SSA) {
            val init = format.initializationData
            val header = init.getOrNull(1)?.decodeToString().orEmpty()
            val dialogueFormat = init.getOrNull(0)?.decodeToString().orEmpty()
            "$header\n[Events]\n$dialogueFormat\n"
        } else {
            null
        }

    /** Whether each sample ends the cue of the one before (PGS display sets). */
    val samplesEndPrevious: Boolean = mime == MimeTypes.APPLICATION_PGS

    /** Whether this track's samples can be shown at all. */
    val supported: Boolean =
        mime == MimeTypes.TEXT_SSA ||
            mime == MimeTypes.APPLICATION_PGS ||
            mime == MimeTypes.APPLICATION_SUBRIP ||
            mime == MimeTypes.TEXT_VTT

    /**
     * The cue of a sample starting at [timeUs], with its end ([OPEN_END] until the next sample
     * ends it); null when it shows nothing.
     */
    fun decode(
        data: ByteArray,
        timeUs: Long,
    ): Pair<Long, SubtitleCue>? =
        when (mime) {
            MimeTypes.TEXT_SSA -> {
                val cue = SsaParser.parse(ssaHeader + data.decodeToString()).cues.firstOrNull()
                cue?.let { timeUs + it.endTime * US_PER_MS to it }
            }
            MimeTypes.APPLICATION_PGS -> PgsParser.parseSample(data)?.let { OPEN_END to it }
            else -> {
                val (durationUs, text) = MatroskaText.decode(mime, data) ?: return null
                val end = if (durationUs == C.TIME_UNSET) timeUs + DEFAULT_CUE_US else timeUs + durationUs
                if (text.isBlank()) null else end to SubtitleCue(0, 0, text)
            }
        }

    internal companion object {
        /** The end of a cue only the next sample ends. */
        const val OPEN_END: Long = Long.MAX_VALUE
        private const val US_PER_MS = 1_000L
        private const val DEFAULT_CUE_US = 3_000_000L
    }
}
