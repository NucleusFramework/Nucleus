package dev.nucleusframework.mediaplayer.engine.demuxed

import dev.nucleusframework.mediaplayer.demux.Format
import dev.nucleusframework.mediaplayer.demux.MimeTypes
import dev.nucleusframework.mediaplayer.subtitle.SubtitleLayout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DemuxedTextTest {
    @Test
    fun ssaSampleUsesTheTrackStyles() {
        val header =
            """
            [Script Info]
            PlayResX: 1280
            PlayResY: 720

            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, Bold, Italic, Alignment
            Style: Top,Arial,36,&H0000FFFF,-1,0,8
            """.trimIndent()
        val format =
            Format
                .Builder()
                .setSampleMimeType(MimeTypes.TEXT_SSA)
                .setInitializationData(
                    listOf(
                        "Format: Start, End, ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text"
                            .encodeToByteArray(),
                        header.encodeToByteArray(),
                    ),
                ).build()
        // As MatroskaExtractor writes a block: the duration is the end time.
        val sample = "Dialogue: 0:00:00:00,0:00:02:50,1,0,Top,,0,0,0,,Hello {\\i1}world".encodeToByteArray()

        val (end, cue) = DemuxedText(format).decode(sample, timeUs = 10_000_000)!!

        assertEquals(12_500_000, end)
        assertEquals("Hello world", cue.text)
        assertEquals(0xFFFFFF00.toInt(), cue.spans.first().color)
        assertTrue(cue.spans.first().bold)
        assertTrue(cue.spans.last().italic)
        assertEquals(SubtitleLayout.Anchor.START, cue.layout.lineAnchor) // top alignment
    }

    @Test
    fun pgsSampleIsOpenEndedAndEmptyDisplaySetShowsNothing() {
        val format = Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_PGS).build()
        val text = DemuxedText(format)
        assertTrue(text.samplesEndPrevious)

        val (end, cue) = assertNotNull(text.decode(pgsDisplaySet(), timeUs = 0))
        assertEquals(DemuxedText.OPEN_END, end)
        assertEquals(2 to 1, cue.bitmap!!.width to cue.bitmap!!.height)

        val clear = segment(0x16, be16(1920) + be16(1080) + listOf(0x10) + be16(1) + listOf(0, 0, 0, 0)) + segment(0x80)
        assertNull(text.decode(clear, timeUs = 1_000_000))
    }

    @Test
    fun subripStaysPlainText() {
        val format = Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_SUBRIP).build()
        val sample = "1\n00:00:00,000 --> 00:00:01,500\nHi there".encodeToByteArray()
        val (end, cue) = DemuxedText(format).decode(sample, timeUs = 0)!!
        assertEquals(1_500_000, end)
        assertEquals("Hi there", cue.text)
    }

    private fun pgsDisplaySet(): ByteArray {
        val composition =
            be16(1920) + be16(1080) + listOf(0x10) + be16(0) + listOf(0x80, 0, 0, 1) + be16(0) + listOf(0, 0) +
                be16(100) + be16(900)
        val palette = listOf(0, 0, 1, 235, 128, 128, 255)
        val rle = listOf(0x01, 0x01, 0x00, 0x00)
        val obj = be16(0) + listOf(0, 0xC0) + be24(rle.size + 4) + be16(2) + be16(1) + rle
        return segment(0x16, composition) + segment(0x14, palette) + segment(0x15, obj) + segment(0x80)
    }

    private fun segment(
        type: Int,
        payload: List<Int> = emptyList(),
    ): ByteArray = (listOf(type) + be16(payload.size) + payload).map { it.toByte() }.toByteArray()

    private fun be16(v: Int) = listOf((v shr 8) and 0xFF, v and 0xFF)

    private fun be24(v: Int) = listOf((v shr 16) and 0xFF, (v shr 8) and 0xFF, v and 0xFF)
}
