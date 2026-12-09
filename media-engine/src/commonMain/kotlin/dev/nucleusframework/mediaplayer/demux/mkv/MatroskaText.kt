package dev.nucleusframework.mediaplayer.demux.mkv

import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.MimeTypes

/**
 * Reads back the raw text samples [MatroskaExtractor] emits, the way Media3 lays them out (no
 * Media3 counterpart: Media3 hands them to its subtitle parsers). Each sample is a one-cue
 * document whose start time is 0 and whose end time is the cue's duration:
 * - SubRip: `1\n00:00:00,000 --> HH:MM:SS,mmm\n<text>`
 * - SSA / ASS: `Dialogue: 0:00:00:00,H:MM:SS:cc,<ReadOrder>,<Layer>,<Style>,<Name>,<MarginL>,<MarginR>,
 *   <MarginV>,<Effect>,<Text>` (one line)
 * - WebVTT: `WEBVTT\n\n00:00:00.000 --> HH:MM:SS.mmm\n<text>`
 */
@Suppress("MagicNumber")
internal object MatroskaText {
    /** The fields of an SSA dialogue line before its text (Start, End, ReadOrder, … Effect). */
    private const val SSA_FIELDS_BEFORE_TEXT = 10
    private const val SSA_DIALOGUE_PREFIX = "Dialogue: "
    private const val TIMING_ARROW = " --> "

    /**
     * The duration (microseconds, or [C.TIME_UNSET] when unreadable) and plain text of [sample],
     * a sample of a track whose sample MIME type is [sampleMimeType]; null for another MIME type or
     * a sample not laid out as Media3 writes it.
     */
    fun decode(
        sampleMimeType: String,
        sample: ByteArray,
    ): Pair<Long, String>? {
        val text = sample.decodeToString()
        return when (sampleMimeType) {
            MimeTypes.APPLICATION_SUBRIP ->
                decodeTimedLines(
                    text,
                    skipLines = 1,
                    lastSeparator = ',',
                    lastDigitsUnitUs = 1000,
                )
            MimeTypes.TEXT_VTT -> decodeTimedLines(text, skipLines = 2, lastSeparator = '.', lastDigitsUnitUs = 1000)
            MimeTypes.TEXT_SSA -> decodeSsa(text)
            else -> null
        }
    }

    /** SubRip and WebVTT: [skipLines] header lines, then `start --> end`, then the cue text. */
    private fun decodeTimedLines(
        text: String,
        skipLines: Int,
        lastSeparator: Char,
        lastDigitsUnitUs: Long,
    ): Pair<Long, String>? {
        val lines = text.replace("\r\n", "\n").split('\n')
        if (lines.size <= skipLines) return null
        val timing = lines[skipLines]
        val arrow = timing.indexOf(TIMING_ARROW)
        if (arrow < 0) return null
        val end = timing.substring(arrow + TIMING_ARROW.length).trim().substringBefore(' ')
        val durationUs = parseTimecode(end, lastSeparator, lastDigitsUnitUs)
        val cue = lines.drop(skipLines + 1).joinToString("\n").trimEnd('\n', '\r')
        return durationUs to cue
    }

    private fun decodeSsa(text: String): Pair<Long, String>? {
        if (!text.startsWith(SSA_DIALOGUE_PREFIX)) return null
        val fields = text.substring(SSA_DIALOGUE_PREFIX.length).split(',', limit = SSA_FIELDS_BEFORE_TEXT + 1)
        if (fields.size <= SSA_FIELDS_BEFORE_TEXT) return null
        val durationUs = parseTimecode(fields[1].trim(), ':', lastDigitsUnitUs = 10_000)
        val cue =
            fields[SSA_FIELDS_BEFORE_TEXT]
                .replace(Regex("\\{[^}]*\\}"), "")
                .replace("\\N", "\n")
                .replace("\\n", "\n")
                .replace("\\h", " ")
                .trimEnd('\n', '\r')
        return durationUs to cue
    }

    /**
     * Parses `H:MM:SS<lastSeparator>F` (hours of any width) into microseconds, F counting
     * [lastDigitsUnitUs]; [C.TIME_UNSET] when malformed.
     */
    private fun parseTimecode(
        timecode: String,
        lastSeparator: Char,
        lastDigitsUnitUs: Long,
    ): Long {
        val separatorIndex = timecode.lastIndexOf(lastSeparator)
        if (separatorIndex < 0) return C.TIME_UNSET
        val hms = timecode.substring(0, separatorIndex).split(':')
        val last = timecode.substring(separatorIndex + 1).toLongOrNull() ?: return C.TIME_UNSET
        if (hms.size != 3) return C.TIME_UNSET
        val hours = hms[0].toLongOrNull() ?: return C.TIME_UNSET
        val minutes = hms[1].toLongOrNull() ?: return C.TIME_UNSET
        val seconds = hms[2].toLongOrNull() ?: return C.TIME_UNSET
        return ((hours * 60 + minutes) * 60 + seconds) * C.MICROS_PER_SECOND + last * lastDigitsUnitUs
    }
}
