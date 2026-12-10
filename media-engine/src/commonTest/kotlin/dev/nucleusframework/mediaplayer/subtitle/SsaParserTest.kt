package dev.nucleusframework.mediaplayer.subtitle

import dev.nucleusframework.mediaplayer.subtitle.SubtitleLayout.Anchor
import dev.nucleusframework.mediaplayer.subtitle.SubtitleLayout.TextAlignment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SsaParserTest {
    private val tolerance = 1e-4f

    @Test
    fun parsesStylesColoursAndOverlappingEvents() {
        val content =
            """
            [Script Info]
            ScriptType: v4.00+
            PlayResX: 1920
            PlayResY: 1080

            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
            Style: Default,Arial,57.564,&H00FFFFFF,&H000000FF,&H80000000,&H00000000,-1,0,0,0,100,100,0,0,1,2,1,2,10,10,10,1
            Style: Boxed,Verdana,54,&H4000FFFF,&H000000FF,&H00FF0000,&H00000000,0,1,1,1,100,100,0,0,3,2,1,8,10,10,10,1

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:03.50,Default,,0,0,0,,Hello, world
            Dialogue: 1,0:00:02.00,0:00:04.00,Boxed,,0,0,0,,Top line
            """.trimIndent()

        val cues = SsaParser.parse(content).cues

        // One cue per dialogue line, in file order, even though they overlap.
        assertEquals(2, cues.size)

        val first = cues[0]
        assertEquals(1_000, first.startTime)
        assertEquals(3_500, first.endTime)
        assertEquals("Hello, world", first.text)
        val firstSpan = first.spans.single()
        assertEquals(0, firstSpan.start)
        assertEquals(first.text.length, firstSpan.end)
        assertTrue(firstSpan.bold)
        assertFalse(firstSpan.italic)
        assertEquals(0xFFFFFFFF.toInt(), firstSpan.color)
        // BorderStyle 1: the outline colour is not a background.
        assertNull(firstSpan.backgroundColor)
        assertEquals("Arial", firstSpan.fontFamily)
        // 57.564 / 1080 is exactly the default 5.33% of the height.
        assertEquals(1f, firstSpan.relativeSize!!, tolerance)
        assertEquals(Anchor.END, first.layout.lineAnchor)
        assertEquals(0.95f, first.layout.line, tolerance)
        assertEquals(Anchor.MIDDLE, first.layout.positionAnchor)
        assertEquals(0.5f, first.layout.position, tolerance)
        assertEquals(TextAlignment.CENTER, first.layout.textAlignment)

        val second = cues[1]
        assertEquals(2_000, second.startTime)
        assertEquals(4_000, second.endTime)
        assertEquals("Top line", second.text)
        val secondSpan = second.spans.single()
        assertFalse(secondSpan.bold)
        assertTrue(secondSpan.italic)
        assertTrue(secondSpan.underline)
        assertTrue(secondSpan.strikethrough)
        // &H4000FFFF: SSA alpha 0x40 flipped to 0xBF, yellow.
        assertEquals(0xBFFFFF00.toInt(), secondSpan.color)
        // BorderStyle 3: the outline colour fills the box.
        assertEquals(0xFF0000FF.toInt(), secondSpan.backgroundColor)
        assertEquals("Verdana", secondSpan.fontFamily)
        assertEquals(54f / 1080f / DEFAULT_SUBTITLE_HEIGHT_FRACTION, secondSpan.relativeSize!!, tolerance)
        assertEquals(Anchor.START, second.layout.lineAnchor)
        assertEquals(0.05f, second.layout.line, tolerance)

        assertEquals(2, SsaParser.parse(content).getActiveCues(2_500).size)
    }

    @Test
    fun appliesPositionAndAlignmentOverridesWithDefaultPlayResolution() {
        val content =
            """
            [V4+ Styles]
            Format: Name, Fontsize, Alignment
            Style: Default,20,2

            [Events]
            Format: Start, End, Style, Text
            Dialogue: 0:00:00.00,0:00:01.00,Default,{\pos(192,144)}Centre
            Dialogue: 0:00:01.00,0:00:02.00,Default,{\an7}Top left
            Dialogue: 0:00:02.00,0:00:03.00,Default,{\a6}Legacy top centre
            Dialogue: 0:00:03.00,0:00:04.00,Default,{\an9\pos(384,0)}Corner
            Dialogue: 0:00:04.00,0:00:05.00,Default,{\move(0,0,96,72)}Moving
            """.trimIndent()

        val cues = SsaParser.parse(content).cues
        assertEquals(5, cues.size)

        // No [Script Info]: 384x288.
        val centre = cues[0]
        assertEquals("Centre", centre.text)
        assertEquals(0.5f, centre.layout.position, tolerance)
        assertEquals(0.5f, centre.layout.line, tolerance)
        assertEquals(SubtitleLayout.LineType.FRACTION, centre.layout.lineType)
        assertEquals(Anchor.END, centre.layout.lineAnchor)
        assertEquals(Anchor.MIDDLE, centre.layout.positionAnchor)
        assertEquals(20f / 288f / DEFAULT_SUBTITLE_HEIGHT_FRACTION, centre.spans.single().relativeSize!!, tolerance)

        val topLeft = cues[1]
        assertEquals("Top left", topLeft.text)
        assertEquals(Anchor.START, topLeft.layout.lineAnchor)
        assertEquals(Anchor.START, topLeft.layout.positionAnchor)
        assertEquals(0.05f, topLeft.layout.line, tolerance)
        assertEquals(0.05f, topLeft.layout.position, tolerance)
        assertEquals(TextAlignment.START, topLeft.layout.textAlignment)

        val legacy = cues[2]
        assertEquals(Anchor.START, legacy.layout.lineAnchor)
        assertEquals(Anchor.MIDDLE, legacy.layout.positionAnchor)
        assertEquals(0.05f, legacy.layout.line, tolerance)
        assertEquals(TextAlignment.CENTER, legacy.layout.textAlignment)

        val corner = cues[3]
        assertEquals(1f, corner.layout.position, tolerance)
        assertEquals(0f, corner.layout.line, tolerance)
        assertEquals(Anchor.END, corner.layout.positionAnchor)
        assertEquals(Anchor.START, corner.layout.lineAnchor)
        assertEquals(TextAlignment.END, corner.layout.textAlignment)

        val moving = cues[4]
        assertEquals(0.25f, moving.layout.position, tolerance)
        assertEquals(0.25f, moving.layout.line, tolerance)
    }

    @Test
    fun derivesMissingPlayResolution() {
        val content =
            """
            [Script Info]
            PlayResY: 720

            [Events]
            Format: Start, End, Text
            Dialogue: 0:00:00.00,0:00:01.00,{\pos(480,360)}Middle
            """.trimIndent()

        val cue = SsaParser.parse(content).cues.single()
        // PlayResX is derived as 720 * 4 / 3 = 960.
        assertEquals(0.5f, cue.layout.position, tolerance)
        assertEquals(0.5f, cue.layout.line, tolerance)
    }

    @Test
    fun handlesLineBreaksAndInlineItalic() {
        val content =
            """
            [Events]
            Format: Layer, Start, End, Style, Text
            Dialogue: 0,0:00:00.00,0:00:01.00,Unknown,{\i1}Line one\NLine two\nthree\hfour{\i0}
            """.trimIndent()

        val cue = SsaParser.parse(content).cues.single()
        assertEquals("Line one\nLine two\nthree\u00A0four", cue.text)
        assertEquals(listOf(SubtitleSpan(0, cue.text.length, italic = true)), cue.spans)
        assertEquals(SubtitleLayout.Default, cue.layout)
    }

    @Test
    fun appliesInlineStyleOverridesPerRun() {
        val content =
            """
            [Script Info]
            PlayResY: 288

            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, Bold, Italic, Alignment
            Style: Default,Arial,20,&H00FFFFFF,0,0,2

            [Events]
            Format: Layer, Start, End, Style, Text
            """.trimIndent() +
                "\nDialogue: 0,0:00:00.00,0:00:01.00,Default," +
                "a {\\b1}bold{\\b0} {\\i1\\c&H0000FF&}red\\Nit{\\r} {\\bord2\\blur1}end"

        val cue = SsaParser.parse(content).cues.single()

        assertEquals("a bold red\nit end", cue.text)
        val bold = cue.spans.single { it.bold }
        assertEquals(2 to 6, bold.start to bold.end)
        val red = cue.spans.single { it.italic }
        assertEquals(7 to 13, red.start to red.end)
        assertEquals(0xFFFF0000.toInt(), red.color)
        // Every run keeps the style's colour and size; tags we do not draw change nothing.
        assertTrue(cue.spans.all { it.relativeSize != null })
        assertEquals(0xFFFFFFFF.toInt(), cue.spans.last().color)
        assertFalse(cue.spans.last().italic)
    }

    @Test
    fun skipsMalformedLines() {
        val content =
            """
            [Events]
            Dialogue: 0:00:00.00,0:00:01.00,Before format
            Format: Start, End, Text
            Dialogue: 0:00:00.00
            Dialogue: bad,0:00:01.00,Bad start
            Dialogue: 0:00:02.00,0:00:01.00,Ends before start
            Dialogue: 0:00:01.00,0:00:02.00,Kept
            """.trimIndent()

        val cue = SsaParser.parse(content).cues.single()
        assertEquals("Kept", cue.text)
    }

    @Test
    fun parsesTimecodes() {
        val content =
            """
            [Events]
            Format: Start, End, Text
            Dialogue: 1:02:03.45,10:00:00.00,Long
            Dialogue: 00:01.50,00:02.00,No hours
            """.trimIndent()

        val cues = SsaParser.parse(content).cues
        assertEquals(2, cues.size)
        assertEquals(3_723_450, cues[0].startTime)
        assertEquals(36_000_000, cues[0].endTime)
        assertEquals(1_500, cues[1].startTime)
        assertEquals(2_000, cues[1].endTime)
    }

    @Test
    fun parsesSsaColours() {
        assertEquals(0xFF0000FF.toInt(), parseSsaColor("&H00FF0000"))
        assertEquals(0xFFFFFFFF.toInt(), parseSsaColor("&H00FFFFFF&"))
        assertEquals(0xFF0000FF.toInt(), parseSsaColor("16711680"))
        assertNull(parseSsaColor("&Hnope"))
        assertNull(parseSsaColor("&H1FFFFFFFF"))
    }
}
