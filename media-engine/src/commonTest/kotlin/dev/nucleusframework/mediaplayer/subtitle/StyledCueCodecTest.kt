package dev.nucleusframework.mediaplayer.subtitle

import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(InternalMediaPlayerApi::class)
class StyledCueCodecTest {
    @Test
    fun plainTextStaysPlain() {
        assertEquals(listOf("a", "b"), StyledCueCodec.decode("a\u0001b").map { it.text })
        assertEquals(emptyList(), StyledCueCodec.decode(""))
        assertEquals("a\u0001b", StyledCueCodec.encode(listOf(SubtitleCue(0, 0, "a"), SubtitleCue(0, 0, "b"))))
    }

    @Test
    fun styledCueRoundTrips() {
        val cue =
            SubtitleCue(
                0,
                0,
                "Hello world",
                spans =
                    listOf(
                        SubtitleSpan(0, 5, bold = true, color = 0xFFFF0000.toInt()),
                        SubtitleSpan(6, 11, italic = true, underline = true, relativeSize = 1.5f, fontFamily = "A, B"),
                    ),
                layout =
                    SubtitleLayout(
                        line = 0.1f,
                        lineAnchor = SubtitleLayout.Anchor.END,
                        position = 0.25f,
                        positionAnchor = SubtitleLayout.Anchor.START,
                        size = 0.5f,
                        textAlignment = SubtitleLayout.TextAlignment.START,
                        windowColor = 0x80000000.toInt(),
                    ),
            )
        assertEquals(listOf(cue), StyledCueCodec.decode(StyledCueCodec.encode(listOf(cue))))
    }

    @Test
    fun missingFieldsAreUnset() {
        val cue = StyledCueCodec.decode("Hi\u001f\u001fn\u001fs\u001f0.5").single()
        assertEquals("Hi", cue.text)
        assertEquals(SubtitleLayout.UNSET, cue.layout.line)
        assertEquals(SubtitleLayout.LineType.NUMBER, cue.layout.lineType)
        assertEquals(0.5f, cue.layout.position)
        assertEquals(SubtitleLayout.UNSET, cue.layout.size)
        assertEquals(emptyList(), cue.spans)
    }
}
