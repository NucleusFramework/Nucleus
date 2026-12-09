package dev.nucleusframework.mediaplayer.linux

import dev.nucleusframework.mediaplayer.subtitle.StyledCueCodec
import dev.nucleusframework.mediaplayer.subtitle.SubtitleSpan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PangoMarkupTest {
    @Test
    fun plainMarkupHasNoSpans() {
        val cue = PangoMarkup.parse("Hello world\n")
        assertEquals("Hello world", cue.text)
        assertTrue(cue.spans.isEmpty())
    }

    @Test
    fun basicTagsBecomeSpans() {
        val cue = PangoMarkup.parse("<b>bold</b> <i>it</i> <u>un</u> <s>st</s>")
        assertEquals("bold it un st", cue.text)
        assertEquals(
            listOf(
                SubtitleSpan(0, 4, bold = true),
                SubtitleSpan(5, 7, italic = true),
                SubtitleSpan(8, 10, underline = true),
                SubtitleSpan(11, 13, strikethrough = true),
            ),
            cue.spans,
        )
    }

    @Test
    fun nestedTagsCombineTheirStyles() {
        val cue = PangoMarkup.parse("<b>a<i>b</i>c</b>")
        assertEquals("abc", cue.text)
        assertEquals(
            listOf(
                SubtitleSpan(0, 1, bold = true),
                SubtitleSpan(1, 2, bold = true, italic = true),
                SubtitleSpan(2, 3, bold = true),
            ),
            cue.spans,
        )
    }

    @Test
    fun spanAttributes() {
        val cue =
            PangoMarkup.parse(
                "<span foreground=\"#FF0000\" background='#00ff0080' font_family=\"DejaVu Sans, Bold\" " +
                    "size=\"x-large\">red</span><span face=\"Mono\" weight=\"700\" style=\"italic\">m</span>",
            )
        assertEquals("redm", cue.text)
        assertEquals(
            listOf(
                SubtitleSpan(
                    0,
                    3,
                    color = 0xFFFF0000.toInt(),
                    backgroundColor = 0x8000FF00.toInt(),
                    relativeSize = 1.44f,
                    fontFamily = "DejaVu Sans, Bold",
                ),
                SubtitleSpan(3, 4, bold = true, italic = true, fontFamily = "Mono"),
            ),
            cue.spans,
        )
    }

    @Test
    fun colourForms() {
        assertEquals(0xFFFFAA00.toInt(), PangoMarkup.color("#fa0"))
        assertEquals(0xFF123456.toInt(), PangoMarkup.color("#123456"))
        assertEquals(0xFF1234AB.toInt(), PangoMarkup.color("#12ff34ffabff"))
        assertEquals(0xFFFF0000.toInt(), PangoMarkup.color("Red"))
        assertEquals(null, PangoMarkup.color("#12345"))
        assertEquals(null, PangoMarkup.color("nope"))
    }

    @Test
    fun entitiesAreDecodedAndOffsetsCountUtf16Units() {
        val cue = PangoMarkup.parse("&amp;&lt;&gt;&quot;&apos;&#65;&#x1F600;<b>x</b>&bogus; & y")
        assertEquals("&<>\"'A\uD83D\uDE00x&bogus; & y", cue.text)
        // The emoji takes two UTF-16 units, so the bold x sits at 8.
        assertEquals(listOf(SubtitleSpan(8, 9, bold = true)), cue.spans)
    }

    @Test
    fun malformedMarkupIsLenient() {
        val cue = PangoMarkup.parse("<b>open <blink>x</blink> <i>a</b> b <c")
        assertEquals("open x a b <c", cue.text)
        // The unknown <blink> changes nothing, and </b> also closes the <i> left open inside it.
        assertEquals(
            listOf(
                SubtitleSpan(0, 7, bold = true),
                SubtitleSpan(7, 8, bold = true, italic = true),
            ),
            cue.spans,
        )
    }

    @Test
    fun spansStopAtTheTrimmedLineBreaks() {
        val cue = PangoMarkup.parse("<i>line one\nline two\n</i>")
        assertEquals("line one\nline two", cue.text)
        assertEquals(listOf(SubtitleSpan(0, 17, italic = true)), cue.spans)
    }

    @Test
    fun nativeCuesAreRewrittenInTheCodec() {
        assertEquals("plain\u0001other", PangoMarkup.toCodec("plain\u0001other"))
        val decoded = StyledCueCodec.decode(PangoMarkup.toCodec("plain <b>\u0001\u0002<b>B</b> &lt;t&gt;"))
        assertEquals(listOf("plain <b>", "B <t>"), decoded.map { it.text })
        assertTrue(decoded[0].spans.isEmpty())
        assertEquals(listOf(SubtitleSpan(0, 1, bold = true)), decoded[1].spans)
    }
}
