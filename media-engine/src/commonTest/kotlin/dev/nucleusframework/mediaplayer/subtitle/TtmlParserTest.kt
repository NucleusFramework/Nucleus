package dev.nucleusframework.mediaplayer.subtitle

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TtmlParserTest {
    private fun ttml(
        body: String,
        head: String = "",
        ttAttributes: String = "",
    ): String =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <tt xmlns="http://www.w3.org/ns/ttml"
            xmlns:ttp="http://www.w3.org/ns/ttml#parameter"
            xmlns:tts="http://www.w3.org/ns/ttml#styling"
            $ttAttributes>
          <head>$head</head>
          <body><div>$body</div></body>
        </tt>
        """.trimIndent()

    private fun assertCue(
        cue: SubtitleCue,
        startMs: Long,
        endMs: Long,
        text: String,
    ) {
        assertEquals(startMs, cue.startTime, "start of '${cue.text}'")
        assertEquals(endMs, cue.endTime, "end of '${cue.text}'")
        assertEquals(text, cue.text)
    }

    @Test
    fun parsesClockFrameTickAndOffsetTimes() {
        val cues =
            TtmlParser
                .parse(
                    ttml(
                        ttAttributes = """ttp:frameRate="25" ttp:tickRate="10000000"""",
                        body =
                            """
                            <p begin="00:00:01.500" end="00:00:02.000">clock</p>
                            <p begin="00:00:03:05" end="00:00:04:00">frames</p>
                            <p begin="50000000t" end="60000000t">ticks</p>
                            <p begin="7s" dur="500ms">offset</p>
                            <p begin="0.5m" end="0.01h">minutes</p>
                            """.trimIndent(),
                    ),
                ).cues

        assertEquals(5, cues.size)
        assertCue(cues[0], 1_500, 2_000, "clock")
        assertCue(cues[1], 3_200, 4_000, "frames")
        assertCue(cues[2], 5_000, 6_000, "ticks")
        assertCue(cues[3], 7_000, 7_500, "offset")
        assertCue(cues[4], 30_000, 36_000, "minutes")
    }

    @Test
    fun parsesSubFramesAndFrameRateMultiplier() {
        val subFrames = TtmlParser.parseTimeExpression("00:00:01:12.1", TtmlParser.FrameAndTickRate(25.0, 2, 1))
        assertTrue(subFrames != null && abs(subFrames - 1_500_000) <= 1, "sub-frames: $subFrames")

        val cues =
            TtmlParser
                .parse(
                    ttml(
                        ttAttributes = """ttp:frameRate="30" ttp:frameRateMultiplier="1000 1001"""",
                        body = """<p begin="00:00:00:15" end="00:00:02:00">ntsc</p>""",
                    ),
                ).cues
        // 15 frames at 29.97 fps = 500.5 ms.
        assertCue(cues.single(), 500, 2_000, "ntsc")

        assertNull(TtmlParser.parseTimeExpression("1.5x", TtmlParser.FrameAndTickRate.DEFAULT))
    }

    @Test
    fun inheritsTimesThroughTheTree() {
        val cues =
            TtmlParser
                .parse(
                    """
                    <tt xmlns="http://www.w3.org/ns/ttml"><body>
                      <div begin="10s" end="20s">
                        <p begin="1s" dur="1s">A</p>
                        <p begin="3s">B</p>
                      </div>
                      <div begin="30s">
                        <p begin="1s">open</p>
                      </div>
                    </body></tt>
                    """.trimIndent(),
                ).cues

        assertEquals(3, cues.size)
        assertCue(cues[0], 11_000, 12_000, "A")
        assertCue(cues[1], 13_000, 20_000, "B")
        assertCue(cues[2], 31_000, Long.MAX_VALUE, "open")
    }

    @Test
    fun slicesSpansWithTheirOwnTiming() {
        val cues = TtmlParser.parse(ttml("""<p begin="0s" end="4s">Hello <span begin="2s">world</span></p>""")).cues

        assertEquals(2, cues.size)
        assertCue(cues[0], 0, 2_000, "Hello")
        assertCue(cues[1], 2_000, 4_000, "Hello world")
    }

    @Test
    fun splitsOverlappingParagraphs() {
        val cues =
            TtmlParser
                .parse(
                    ttml(
                        """
                        <p begin="0s" end="2s">A</p>
                        <p begin="1s" end="3s">B</p>
                        """.trimIndent(),
                    ),
                ).cues

        assertEquals(3, cues.size)
        assertCue(cues[0], 0, 1_000, "A")
        assertCue(cues[1], 1_000, 2_000, "A\nB")
        assertCue(cues[2], 2_000, 3_000, "B")
    }

    @Test
    fun keepsOneCuePerRegionAcrossUnrelatedEvents() {
        val cues =
            TtmlParser
                .parse(
                    ttml(
                        head =
                            """
                            <layout>
                              <region xml:id="top" tts:origin="0% 0%" tts:extent="100% 20%"/>
                              <region xml:id="bottom" tts:origin="0% 80%" tts:extent="100% 20%"/>
                            </layout>
                            """.trimIndent(),
                        body =
                            """
                            <p begin="0s" end="4s" region="top">X</p>
                            <p begin="1s" end="2s" region="bottom">Y</p>
                            """.trimIndent(),
                    ),
                ).cues

        assertEquals(2, cues.size)
        assertCue(cues[0], 0, 4_000, "X")
        assertCue(cues[1], 1_000, 2_000, "Y")
    }

    @Test
    fun resolvesReferentialStyleChainsAndInlineStyles() {
        val cue =
            TtmlParser
                .parse(
                    ttml(
                        head =
                            """
                            <styling>
                              <style xml:id="base" tts:color="yellow" tts:fontWeight="bold"/>
                              <style xml:id="derived" style="base" tts:fontStyle="italic" tts:backgroundColor="#00000080"/>
                            </styling>
                            """.trimIndent(),
                        body =
                            """
                            <p begin="0s" end="1s" style="derived">Hi <span tts:color="#FF0000"
                              tts:textDecoration="underline">red</span></p>
                            """.trimIndent(),
                    ),
                ).cues
                .single()

        assertEquals("Hi red", cue.text)
        assertEquals(
            listOf(
                SubtitleSpan(
                    start = 0,
                    end = 3,
                    bold = true,
                    italic = true,
                    color = 0xFFFFFF00.toInt(),
                    backgroundColor = 0x80000000.toInt(),
                ),
                SubtitleSpan(
                    start = 3,
                    end = 6,
                    bold = true,
                    italic = true,
                    underline = true,
                    color = 0xFFFF0000.toInt(),
                    backgroundColor = 0x80000000.toInt(),
                ),
            ),
            cue.spans,
        )
    }

    @Test
    fun innerStylesOverrideOuterOnes() {
        val cue =
            TtmlParser
                .parse(
                    ttml(
                        """
                        <p begin="0s" end="1s" tts:fontWeight="bold"
                          tts:fontFamily="serif">a<span tts:fontWeight="normal">b</span></p>
                        """.trimIndent(),
                    ),
                ).cues
                .single()

        assertEquals("ab", cue.text)
        assertEquals(
            listOf(
                SubtitleSpan(0, 1, bold = true, fontFamily = "serif"),
                SubtitleSpan(1, 2, fontFamily = "serif"),
            ),
            cue.spans,
        )
    }

    @Test
    fun mapsFontSizes() {
        val cues =
            TtmlParser
                .parse(
                    ttml(
                        ttAttributes = """tts:extent="1920px 1080px"""",
                        body =
                            """
                            <p begin="0s" end="1s" tts:fontSize="200%">percent</p>
                            <p begin="1s" end="2s" tts:fontSize="1.5em">em</p>
                            <p begin="2s" end="3s" tts:fontSize="54px">pixels</p>
                            """.trimIndent(),
                    ),
                ).cues

        assertEquals(3, cues.size)
        assertEquals(2f, cues[0].spans.single().relativeSize!!, 1e-3f)
        assertEquals(1.5f, cues[1].spans.single().relativeSize!!, 1e-3f)
        assertEquals(0.05f / 0.0533f, cues[2].spans.single().relativeSize!!, 1e-3f)
    }

    @Test
    fun placesRegionsLikeMedia3() {
        val cues =
            TtmlParser
                .parse(
                    ttml(
                        ttAttributes = """tts:extent="1920px 1080px"""",
                        head =
                            """
                            <layout>
                              <region xml:id="top" tts:origin="10% 5%" tts:extent="80% 20%"/>
                              <region xml:id="bottom" tts:origin="192px 864px" tts:extent="1536px 108px" tts:displayAlign="after"/>
                            </layout>
                            """.trimIndent(),
                        body =
                            """
                            <p begin="0s" end="1s" region="top" tts:textAlign="left">Top</p>
                            <p begin="0s" end="1s" region="bottom">Bottom</p>
                            """.trimIndent(),
                    ),
                ).cues

        // One cue per region, in region id order.
        assertEquals(listOf("Bottom", "Top"), cues.map { it.text })

        val bottom = cues[0].layout
        assertEquals(0.1f, bottom.position, 1e-4f)
        assertEquals(SubtitleLayout.Anchor.START, bottom.positionAnchor)
        assertEquals(0.9f, bottom.line, 1e-4f)
        assertEquals(SubtitleLayout.LineType.FRACTION, bottom.lineType)
        assertEquals(SubtitleLayout.Anchor.END, bottom.lineAnchor)
        assertEquals(0.8f, bottom.size, 1e-4f)
        assertEquals(SubtitleLayout.TextAlignment.CENTER, bottom.textAlignment)

        val top = cues[1].layout
        assertEquals(0.1f, top.position, 1e-4f)
        assertEquals(0.05f, top.line, 1e-4f)
        assertEquals(SubtitleLayout.Anchor.START, top.lineAnchor)
        assertEquals(0.8f, top.size, 1e-4f)
        assertEquals(SubtitleLayout.TextAlignment.START, top.textAlignment)

        // A declared region sizes its text at one cell (1/15 of the height by default).
        assertEquals((1f / 15f) / 0.0533f, cues[1].spans.single().relativeSize!!, 1e-3f)
    }

    @Test
    fun leavesTheLayoutUnsetWithoutRegion() {
        val cue = TtmlParser.parse(ttml("""<p begin="0s" end="1s" region="missing">plain</p>""")).cues.single()

        assertEquals(SubtitleLayout.Default, cue.layout)
        assertTrue(cue.spans.isEmpty())
    }

    @Test
    fun handlesLineBreaksEntitiesAndWhitespace() {
        val cues =
            TtmlParser
                .parse(
                    ttml(
                        """
                        <p begin="0s" end="1s">Line &amp; one<br/>Line &lt;two&gt; &#233;&#x1F600;</p>
                        <p begin="1s" end="2s">
                            Hello
                            world  <br/>
                            again
                        </p>
                        """.trimIndent(),
                    ),
                ).cues

        assertEquals(2, cues.size)
        assertEquals("Line & one\nLine <two> é😀", cues[0].text)
        assertEquals("Hello world\nagain", cues[1].text)
    }

    @Test
    fun skipsUnsupportedElementsAndMalformedTimes() {
        val cues =
            TtmlParser
                .parse(
                    ttml(
                        """
                        <p begin="bogus" end="1s">broken</p>
                        <p begin="1s" end="2s">kept<unknown>dropped</unknown></p>
                        <p begin="2s" end="3s">ruby <span tts:ruby="container"><span tts:ruby="base">base</span><span tts:ruby="text">annotation</span></span></p>
                        """.trimIndent(),
                    ),
                ).cues

        assertEquals(listOf("kept", "ruby base"), cues.map { it.text })
    }

    @Test
    fun readsPrefixedElementsCommentsCdataAndDeclarations() {
        val content =
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE tt [ <!ENTITY foo "bar"> ]>
            <!-- leading comment -->
            <tt:tt xmlns:tt="http://www.w3.org/ns/ttml"><tt:body><tt:div>
              <tt:p begin='1s' end='2s'>a<!-- c -->b<![CDATA[<c>&amp;]]>&unknown;</tt:p>
            </tt:div></tt:body></tt:tt>
            """.trimIndent()

        assertCue(TtmlParser.parse(content).cues.single(), 1_000, 2_000, "ab<c>&amp;&unknown;")
    }

    @Test
    fun returnsNothingForGarbage() {
        assertTrue(TtmlParser.parse("").cues.isEmpty())
        assertTrue(TtmlParser.parse("not xml at all < >").cues.isEmpty())
        assertTrue(TtmlParser.parse("<tt><body><div><p begin=\"1s\" end=\"2s\">unterminated").cues.isNotEmpty())
    }

    @Test
    fun tokenizesXml() {
        val reader = TtmlXmlReader("<a x:y='1 &lt; 2' xmlns:x=\"urn:x\" plain=\"v\"><b/>t<!--c-->u</a>")

        assertEquals(TtmlXmlReader.Event.START_TAG, reader.next())
        assertEquals("a", reader.name)
        val prefixed = reader.attributes.first { it.localName == "y" }
        assertEquals("x", prefixed.prefix)
        assertEquals("urn:x", prefixed.namespace)
        assertEquals("1 < 2", prefixed.value)
        assertEquals(2, reader.attributes.size)
        assertNull(reader.attributes.first { it.localName == "plain" }.namespace)

        assertEquals(TtmlXmlReader.Event.START_TAG, reader.next())
        assertEquals("b", reader.name)
        assertEquals(TtmlXmlReader.Event.END_TAG, reader.next())
        assertEquals("b", reader.name)
        assertEquals(TtmlXmlReader.Event.TEXT, reader.next())
        assertEquals("tu", reader.text)
        assertEquals(TtmlXmlReader.Event.END_TAG, reader.next())
        assertEquals("a", reader.name)
        assertEquals(0, reader.depth)
        assertEquals(TtmlXmlReader.Event.END_DOCUMENT, reader.next())
    }

    @Test
    fun decodesCharacterReferences() {
        assertEquals("<>&\"'", decodeTtmlXmlEntities("&lt;&gt;&amp;&quot;&apos;"))
        assertEquals("Aé😀", decodeTtmlXmlEntities("&#65;&#xE9;&#X1F600;"))
        assertEquals("&nbsp; & &#xZZ;", decodeTtmlXmlEntities("&nbsp; & &#xZZ;"))
    }

    @Test
    fun parsesColors() {
        assertEquals(0x80FF0000.toInt(), TtmlColors.parse("rgba(255,0,0,128)"))
        assertEquals(0x80FF0000.toInt(), TtmlColors.parse("#FF000080"))
        assertEquals(0xFF00FF00.toInt(), TtmlColors.parse("rgb(0, 255, 0)"))
        assertEquals(0x00000000, TtmlColors.parse("transparent"))
        assertEquals(0xFFFFFFFF.toInt(), TtmlColors.parse("White"))
        assertNull(TtmlColors.parse("nope"))
        assertNull(TtmlColors.parse("#12345"))
    }
}
