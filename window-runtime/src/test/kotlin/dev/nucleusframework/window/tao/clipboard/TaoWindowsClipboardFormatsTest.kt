package dev.nucleusframework.window.tao.clipboard

import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TaoWindowsClipboardFormatsTest {
    @Test
    fun `unicode text round-trips with surrogate pairs and stops at the terminator`() {
        val text = "héllo 👋 שלום"
        val encoded = encodeUnicodeText(text)
        assertEquals(0, encoded[encoded.size - 1].toInt())
        assertEquals(text, decodeUnicodeText(encoded + ByteArray(16) { 0x41 }))
    }

    @Test
    fun `cf_html offsets are utf-8 byte offsets and point at the fragment`() {
        val fragment = "<b>Grüße 👋</b>"
        val bytes = encodeCfHtml(fragment)
        val header = String(bytes, Charsets.ISO_8859_1).substringBefore("<html>")
        val offsets =
            header.lines().filter { ':' in it }.associate { line ->
                line.substringBefore(':') to line.substringAfter(':')
            }
        assertEquals("0.9", offsets["Version"])
        offsets.filterKeys { it != "Version" }.values.forEach { assertEquals(10, it.length) }
        val startFragment = offsets.getValue("StartFragment").toInt()
        val endFragment = offsets.getValue("EndFragment").toInt()
        assertEquals(fragment, String(bytes, startFragment, endFragment - startFragment, Charsets.UTF_8))
        val startHtml = offsets.getValue("StartHTML").toInt()
        val endHtml = offsets.getValue("EndHTML").toInt()
        assertTrue(String(bytes, startHtml, endHtml - startHtml, Charsets.UTF_8).startsWith("<html>"))
        assertEquals(0, bytes[endHtml].toInt(), "NUL terminator right after EndHTML")
        assertEquals(endHtml + 1, bytes.size)

        val decoded = assertNotNull(decodeCfHtml(bytes))
        assertEquals(fragment, decoded.fragment)
    }

    @Test
    fun `a whole document gets its markers inside the body`() {
        val document = "<html><head><style>b{color:red}</style></head><BODY class=x><b>x</b></BODY></html>"
        val decoded = assertNotNull(decodeCfHtml(encodeCfHtml(document)))
        assertEquals("<b>x</b>", decoded.fragment)
        assertTrue(decoded.document.contains("<style>"))
    }

    @Test
    fun `reads the header Chrome writes, with -1 and padding past EndHTML`() {
        val body = "<html>\r\n<body>\r\n<!--StartFragment--><i>é</i><!--EndFragment-->\r\n</body>\r\n</html>"
        val headerTemplate =
            "Version:0.9\r\nStartHTML:%010d\r\nEndHTML:%010d\r\nStartFragment:%010d\r\nEndFragment:%010d\r\n" +
                "SourceURL:https://example.com/a:b\r\n"
        val headerLength = String.format(headerTemplate, 0, 0, 0, 0).length
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val start = headerLength + body.indexOf("<i>")
        val end = headerLength + body.toByteArray().size - "<!--EndFragment-->\r\n</body>\r\n</html>".length
        val header = String.format(headerTemplate, headerLength, headerLength + bodyBytes.size, start, end)
        val padded = header.toByteArray(Charsets.US_ASCII) + bodyBytes + ByteArray(13)
        assertEquals("<i>é</i>", assertNotNull(decodeCfHtml(padded)).fragment)

        // Version 1.0 lets StartHTML / EndHTML be -1; unpadded values too.
        val noContext = "Version:1.0\r\nStartHTML:-1\r\nEndHTML:-1\r\nStartFragment:%d\r\nEndFragment:%d\r\n"
        val length = String.format(noContext, 100, 100).length
        val minimal =
            String.format(noContext, length, length + 3).let { h ->
                String.format(
                    noContext,
                    h.length,
                    h.length + 3,
                )
            }
        val decoded = assertNotNull(decodeCfHtml((minimal + "<a>").toByteArray()))
        assertEquals("<a>", decoded.fragment)
    }

    @Test
    fun `falls back to the markers when the offsets are wrong`() {
        val raw =
            "Version:0.9\r\nStartHTML:0000000000\r\nEndHTML:0000099999\r\n" +
                "StartFragment:0000000000\r\nEndFragment:0000000000\r\n" +
                "<html><body><!--StartFragment-->ok<!--EndFragment--></body></html>"
        assertEquals("ok", assertNotNull(decodeCfHtml(raw.toByteArray())).fragment)
        assertNull(decodeCfHtml("Version:0.9\r\n".toByteArray()))
    }

    @Test
    fun `dibv5 round-trips through the bmp reader with alpha`() {
        val image = BufferedImage(3, 2, BufferedImage.TYPE_INT_ARGB)
        image.setRGB(0, 0, 0xFFFF0000.toInt())
        image.setRGB(2, 1, 0x800000FF.toInt())
        image.setRGB(1, 0, 0x00000000)
        val decoded = assertNotNull(decodeDib(encodeDibV5(image)))
        assertEquals(3, decoded.width)
        assertEquals(2, decoded.height)
        assertEquals(0xFFFF0000.toInt(), decoded.getRGB(0, 0))
        assertEquals(0x800000FF.toInt(), decoded.getRGB(2, 1))
    }

    @Test
    fun `skia converts between png and dib like imageio, alpha included`() {
        val image = BufferedImage(3, 2, BufferedImage.TYPE_INT_ARGB)
        image.setRGB(0, 0, 0xFFFF0000.toInt())
        image.setRGB(2, 1, 0x800000FF.toInt())
        val dib = assertNotNull(pngToDibV5(assertNotNull(encodePng(image))))
        assertContentEquals(encodeDibV5(image), dib)

        val decoded = assertNotNull(decodeImage(assertNotNull(dibToPng(dib))))
        assertEquals(0xFFFF0000.toInt(), decoded.getRGB(0, 0))
        assertEquals(0x800000FF.toInt(), decoded.getRGB(2, 1))
        assertEquals(0, decoded.getRGB(1, 0))

        assertNull(pngToDibV5(byteArrayOf(1, 2, 3)))
        assertNull(dibToPng(ByteArray(64)))
    }

    @Test
    fun `reads a 24-bit bottom-up CF_DIB with GlobalSize padding`() {
        val width = 2
        val height = 2
        val stride = 8 // 2 px * 3 bytes, padded to 4
        val dib = ByteBuffer.allocate(40 + stride * height + 16).order(ByteOrder.LITTLE_ENDIAN)
        dib
            .putInt(40)
            .putInt(width)
            .putInt(height)
            .putShort(1)
            .putShort(24)
            .putInt(0)
            .putInt(0)
        dib
            .putInt(0)
            .putInt(0)
            .putInt(0)
            .putInt(0)
        // Bottom row first: blue, green; then top row: red, white.
        dib.put(byteArrayOf(-1, 0, 0, 0, -1, 0, 0, 0))
        dib.put(byteArrayOf(0, 0, -1, -1, -1, -1, 0, 0))
        for (decoded in listOf(decodeDib(dib.array()), dibToPng(dib.array())?.let(::decodeImage))) {
            assertNotNull(decoded)
            assertEquals(0xFFFF0000.toInt(), decoded.getRGB(0, 0))
            assertEquals(0xFFFFFFFF.toInt(), decoded.getRGB(1, 0))
            assertEquals(0xFF0000FF.toInt(), decoded.getRGB(0, 1))
            assertEquals(0xFF00FF00.toInt(), decoded.getRGB(1, 1))
        }
    }

    @Test
    fun `rtf keeps its bytes and gains a terminator`() {
        val rtf = "{\\rtf1\\ansi caf\\'e9}".toByteArray(Charsets.ISO_8859_1)
        val encoded = encodeRtf(rtf)
        assertEquals(0, encoded.last().toInt())
        assertContentEquals(rtf, trimAtNul(encoded + ByteArray(8)))
    }
}
