// A port of Media3's format state machine: kept close to the original.
@file:Suppress("MagicNumber", "DestructuringDeclarationWithTooManyEntries")

package dev.nucleusframework.mediaplayer.subtitle

/**
 * Parser for Scenarist SCC files: CEA-608 captions of field 1 written as hexadecimal byte pairs.
 *
 * After the `Scenarist_SCC V1.0` header, each line is `HH:MM:SS:FF` (`;`, `.` or `,` before the
 * frames for drop-frame timecode) followed by 4-digit hexadecimal words. Each word is one byte
 * pair, decoded by [Cea608Decoder] at the line's time plus one frame (1001/30 ms) per word before
 * it; each line is one decoder sample. A caption lasts from the byte pair that puts it on screen to
 * the one that clears or replaces it, so every update of a roll-up or paint-on caption is a cue of
 * its own. Roll-up and paint-on captions left on screen for [STUCK_CAPTION_TIMEOUT_MS] with no
 * update are cleared (ANSI/CTA-608-E Annex C.9); a caption still on screen at the end of the file
 * lasts [LAST_CUE_DURATION_MS].
 */
internal object SccParser {
    private val TIMECODE_LINE = Regex("""^(\d+):(\d{2}):(\d{2})([:;.,])(\d{2})\s+(.*)$""")
    private val HEX_WORD = Regex("^[0-9a-fA-F]{4}$")

    /** The minimum stuck-caption timeout of ANSI/CTA-608-E Annex C.9, as Media3 uses for 608. */
    private const val STUCK_CAPTION_TIMEOUT_MS = 16_000L

    /** How long a caption still on screen at the end of the file stays up. */
    private const val LAST_CUE_DURATION_MS = 5_000L

    private const val NOMINAL_FRAME_RATE = 30L

    /**
     * Parses the content of an SCC file.
     *
     * @param content The SCC file content
     * @param channel 1 for CC1, 2 for CC2
     */
    fun parse(
        content: String,
        channel: Int = 1,
    ): SubtitleCueList {
        val lines =
            content
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .iterator()
        if (!lines.hasNext() || !lines.next().removePrefix("\uFEFF").startsWith("Scenarist_SCC")) {
            return SubtitleCueList()
        }

        val decoder = Cea608Decoder(channel)
        val output = CueTracker()
        var lastTimeMs = 0L
        for (line in lines) {
            val match = TIMECODE_LINE.matchEntire(line) ?: continue
            val (hours, minutes, seconds, separator, frames, data) = match.destructured
            val firstFrame =
                frameNumber(
                    hours = hours.toLong(),
                    minutes = minutes.toLong(),
                    seconds = seconds.toLong(),
                    frames = frames.toLong(),
                    dropFrame = separator != ":",
                )
            var timeMs = lastTimeMs
            var index = 0L
            for (word in data.split(' ', '\t')) {
                if (!HEX_WORD.matches(word)) continue
                // Byte pairs are sent one per frame; time never runs backwards.
                timeMs = maxOf(frameToMs(firstFrame + index++), lastTimeMs)
                clearIfStuck(decoder, output, timeMs)
                val value = word.toInt(16)
                decoder.decode(value shr 8, value and 0xFF)
                output.show(decoder.cues, timeMs)
                lastTimeMs = timeMs
            }
            if (index > 0) {
                decoder.endSample(timeMs)
                output.show(decoder.cues, timeMs)
            }
        }
        return SubtitleCueList(output.finish(decoder.lastCueUpdateMs?.plus(STUCK_CAPTION_TIMEOUT_MS)))
    }

    private fun clearIfStuck(
        decoder: Cea608Decoder,
        output: CueTracker,
        timeMs: Long,
    ) {
        val deadline = (decoder.lastCueUpdateMs ?: return) + STUCK_CAPTION_TIMEOUT_MS
        if (timeMs < deadline) return
        decoder.clearStuckCaptions()
        output.show(decoder.cues, deadline)
    }

    /**
     * The frame number of a timecode at 30000/1001 frames per second. Drop-frame timecode skips
     * frame numbers 0 and 1 of every minute but each tenth.
     */
    private fun frameNumber(
        hours: Long,
        minutes: Long,
        seconds: Long,
        frames: Long,
        dropFrame: Boolean,
    ): Long {
        val nominal = ((hours * 3600 + minutes * 60 + seconds) * NOMINAL_FRAME_RATE) + frames
        if (!dropFrame) return nominal
        val totalMinutes = hours * 60 + minutes
        return nominal - 2 * (totalMinutes - totalMinutes / 10)
    }

    private fun frameToMs(frame: Long): Long = (frame * 1001 + NOMINAL_FRAME_RATE / 2) / NOMINAL_FRAME_RATE

    /** Turns the successive screens of the decoder into timed cues. */
    private class CueTracker {
        private val cues = mutableListOf<SubtitleCue>()
        private var shown: List<Cea608Cue> = emptyList()
        private var shownSinceMs = 0L

        fun show(
            next: List<Cea608Cue>,
            timeMs: Long,
        ) {
            if (next == shown) return
            close(timeMs)
            shown = next
            shownSinceMs = timeMs
        }

        fun finish(stuckDeadlineMs: Long?): List<SubtitleCue> {
            val end = shownSinceMs + LAST_CUE_DURATION_MS
            close(if (stuckDeadlineMs != null) minOf(end, stuckDeadlineMs) else end)
            shown = emptyList()
            return cues
        }

        private fun close(endMs: Long) {
            if (endMs <= shownSinceMs) return
            for (cue in shown) {
                cues += SubtitleCue(shownSinceMs, endMs, cue.text, cue.spans, cue.layout, null)
            }
        }
    }
}
