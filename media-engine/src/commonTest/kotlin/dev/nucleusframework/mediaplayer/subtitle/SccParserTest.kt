package dev.nucleusframework.mediaplayer.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SccParserTest {
    @Test
    fun popOnCaptionShowsFromEndOfCaptionToErase() {
        val scc =
            scc(
                "00:00:01:00" to listOf(RCL, RCL, ENM, ENM, PAC_ROW_15, PAC_ROW_15) + text("HELLO") + listOf(EOC, EOC),
                "00:00:03:00" to listOf(EDM, EDM),
            )

        val cues = SccParser.parse(scc).cues

        assertEquals(1, cues.size)
        val cue = cues[0]
        assertEquals("HELLO", cue.text)
        // End of caption is the 10th byte pair of a line starting at frame 30.
        assertEquals(ms(30 + 9), cue.startTime)
        assertEquals(ms(90), cue.endTime)
        assertEquals(SubtitleLayout.LineType.NUMBER, cue.layout.lineType)
        assertEquals(-2f, cue.layout.line)
        assertEquals(SubtitleLayout.Anchor.START, cue.layout.positionAnchor)
        assertEquals(0.1f, cue.layout.position)
        assertEquals(SubtitleLayout.TextAlignment.START, cue.layout.textAlignment)
        assertTrue(cue.spans.isEmpty())
    }

    @Test
    fun rollUpEmitsCueForEachUpdate() {
        val scc =
            scc(
                "00:00:05:00" to listOf(RU2, RU2, CR, CR, PAC_ROW_15, PAC_ROW_15) + text("ONE"),
                "00:00:07:00" to listOf(CR, CR) + text("TWO"),
                "00:00:09:00" to listOf(CR, CR) + text("THREE"),
                "00:00:11:00" to listOf(EDM, EDM),
            )

        val cues = SccParser.parse(scc).cues

        assertEquals(listOf("ONE", "ONE\nTWO", "TWO\nTHREE"), cues.map { it.text })
        // Each update shows once its line is decoded, at the line's last byte pair.
        assertEquals(listOf(ms(157), ms(213), ms(274)), cues.map { it.startTime })
        assertEquals(listOf(ms(213), ms(274), ms(330)), cues.map { it.endTime })
        assertTrue(cues.all { it.layout.line == -2f && it.layout.positionAnchor == SubtitleLayout.Anchor.START })
    }

    @Test
    fun midRowCodesStyleText() {
        val scc =
            scc(
                "00:00:01:00" to
                    listOf(RCL, RCL, ENM, ENM, PAC_ROW_15, PAC_ROW_15) +
                    text("AB") + listOf(MID_ROW_ITALIC) + text("CD") + listOf(MID_ROW_RED) + text("EF") +
                    listOf(EOC, EOC),
                "00:00:03:00" to listOf(EDM, EDM),
            )

        val cue = SccParser.parse(scc).cues.single()

        // A mid-row code is shown as a space.
        assertEquals("AB CD EF", cue.text)
        assertEquals(
            listOf(
                SubtitleSpan(3, 6, italic = true),
                SubtitleSpan(6, 8, color = 0xFFFF0000.toInt()),
            ),
            cue.spans,
        )
    }

    @Test
    fun decodesSpecialAndExtendedCharacters() {
        val scc =
            scc(
                "00:00:01:00" to
                    listOf(RCL, RCL, ENM, ENM, PAC_ROW_15, PAC_ROW_15) +
                    // Music note, then "E" replaced by the extended "É", then the basic-set "á" (0x2A).
                    listOf(word(0x11, 0x37)) + text(" E") + listOf(word(0x12, 0x21)) + text("*") +
                    listOf(EOC, EOC),
                "00:00:03:00" to listOf(EDM, EDM),
            )

        assertEquals(
            "♪ Éá",
            SccParser
                .parse(scc)
                .cues
                .single()
                .text,
        )
    }

    @Test
    fun readsDropFrameTimecodes() {
        val scc =
            scc(
                "00:01:00;02" to listOf(RCL, RCL, ENM, ENM, PAC_ROW_15, PAC_ROW_15) + text("DROPS") + listOf(EOC, EOC),
                "00:10:00;00" to listOf(EDM, EDM),
            )

        val cue = SccParser.parse(scc).cues.single()

        // 00:01:00;02 is frame 1800 (frames 0 and 1 of minute 1 are dropped), EOC is its 10th byte pair.
        assertEquals(60_360L, cue.startTime)
        // 00:10:00;00 is frame 17982, 599 999.4 ms.
        assertEquals(599_999L, cue.endTime)
    }

    @Test
    fun rejectsFileWithoutHeader() {
        assertTrue(SccParser.parse("00:00:01:00\t9420 9420").cues.isEmpty())
    }

    private fun scc(vararg lines: Pair<String, List<String>>): String =
        buildString {
            append("Scenarist_SCC V1.0\n\n")
            for ((time, words) in lines) {
                append(time).append('\t').append(words.joinToString(" ")).append("\n\n")
            }
        }

    /** ASCII text as byte pairs, padded with a null byte. */
    private fun text(value: String): List<String> =
        value.chunked(2).map { word(it[0].code, it.getOrNull(1)?.code ?: 0) }

    private fun ms(frame: Long): Long = (frame * 1001 + 15) / 30

    private fun ms(frame: Int): Long = ms(frame.toLong())

    private companion object {
        /** A byte pair as an SCC word, with odd parity bits set. */
        fun word(
            byte1: Int,
            byte2: Int,
        ): String = ((withParity(byte1) shl 8) or withParity(byte2)).toString(16).padStart(4, '0')

        fun withParity(byte: Int): Int = if (byte.countOneBits() % 2 == 0) byte or 0x80 else byte

        val RCL = word(0x14, 0x20)
        val ENM = word(0x14, 0x2E)
        val EOC = word(0x14, 0x2F)
        val EDM = word(0x14, 0x2C)
        val RU2 = word(0x14, 0x25)
        val CR = word(0x14, 0x2D)

        // Row 15 (row code 14 with the next-row-down bit), cursor at column 0.
        val PAC_ROW_15 = word(0x14, 0x70)
        val MID_ROW_ITALIC = word(0x11, 0x2E)
        val MID_ROW_RED = word(0x11, 0x28)
    }
}
