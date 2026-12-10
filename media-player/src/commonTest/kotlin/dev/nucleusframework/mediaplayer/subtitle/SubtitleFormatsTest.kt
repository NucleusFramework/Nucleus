package dev.nucleusframework.mediaplayer.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals

class SubtitleFormatsTest {
    private fun detect(
        src: String,
        content: String,
    ) = detectSubtitleFormat(src, content.encodeToByteArray())

    @Test
    fun contentWinsOverExtension() {
        assertEquals(SubtitleFormat.WEBVTT, detect("a.srt", "WEBVTT\n\n00:00.000 --> 00:01.000\nHi"))
        assertEquals(SubtitleFormat.SSA, detect("a.txt", "[Script Info]\nScriptType: v4.00+"))
        assertEquals(SubtitleFormat.SCC, detect("captions", "Scenarist_SCC V1.0\n"))
        assertEquals(
            SubtitleFormat.TTML,
            detect("a.xml", "<?xml version=\"1.0\"?>\n<tt xmlns=\"http://www.w3.org/ns/ttml\">"),
        )
        assertEquals(
            SubtitleFormat.PGS,
            detectSubtitleFormat("a.srt", byteArrayOf('P'.code.toByte(), 'G'.code.toByte(), 0, 0)),
        )
    }

    @Test
    fun extensionWhenContentSaysNothing() {
        assertEquals(SubtitleFormat.SSA, detect("https://host/sub.ass?token=1", "garbage"))
        assertEquals(SubtitleFormat.TTML, detect("sub.dfxp", "garbage"))
        assertEquals(SubtitleFormat.SRT, detect("sub", "1\n00:00:01,000 --> 00:00:02,000\nHi"))
    }

    @Test
    fun xmlThatIsNotTtmlIsNotTtml() {
        assertEquals(SubtitleFormat.SRT, detect("data", "<?xml version=\"1.0\"?><svg/>"))
    }

    @Test
    fun decodesUtf16AndDropsUtf8Bom() {
        val utf16le = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 'H'.code.toByte(), 0, 'i'.code.toByte(), 0)
        assertEquals("Hi", decodeSubtitleText(utf16le))
        val utf16be = byteArrayOf(0xFE.toByte(), 0xFF.toByte(), 0, 'H'.code.toByte(), 0, 'i'.code.toByte())
        assertEquals("Hi", decodeSubtitleText(utf16be))
        assertEquals(
            "Hi",
            decodeSubtitleText(
                byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(), 'H'.code.toByte(), 'i'.code.toByte()),
            ),
        )
        assertEquals(
            SubtitleFormat.SSA,
            detectSubtitleFormat(
                "a",
                byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "[Script Info]".flatMap { listOf(it.code.toByte(), 0) },
            ),
        )
    }

    @Test
    fun spansBecomeAnnotations() {
        val cue =
            SubtitleCue(
                0,
                1000,
                "Hello world",
                spans = listOf(SubtitleSpan(0, 5, bold = true), SubtitleSpan(6, 99, italic = true)),
            )
        val text = cue.toAnnotatedString()
        assertEquals("Hello world", text.text)
        assertEquals(listOf(0 to 5, 6 to 11), text.spanStyles.map { it.start to it.end })
    }
}
