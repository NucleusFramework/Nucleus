package dev.nucleusframework.window.tao.clipboard

import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TaoLinuxClipboardFormatsTest {
    private val chromiumMeta = "<meta http-equiv=\"content-type\" content=\"text/html; charset=utf-8\">"

    @Test
    fun `html without a charset is declared utf-8 with Chromium's prefix`() {
        assertEquals("$chromiumMeta<b>café 👋</b>", encodeLinuxHtml("<b>café 👋</b>").toString(Charsets.UTF_8))
    }

    @Test
    fun `html that declares a charset is written unchanged`() {
        val html = "<html><head><meta charset=\"utf-8\"></head><body>x</body></html>"
        assertEquals(html, encodeLinuxHtml(html).toString(Charsets.UTF_8))
    }

    @Test
    fun `html is read as utf-8, or utf-16 after a BOM, without trailing NULs`() {
        val html = "<b>אבג ✅ 🍕</b>"
        assertEquals(html, decodeLinuxHtml(html.toByteArray(Charsets.UTF_8) + 0))
        assertEquals(
            html,
            decodeLinuxHtml(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + html.toByteArray()),
        )
        assertEquals(
            html,
            decodeLinuxHtml(
                byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + html.toByteArray(Charsets.UTF_16LE),
            ),
        )
        assertEquals(
            html,
            decodeLinuxHtml(
                byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + html.toByteArray(Charsets.UTF_16BE),
            ),
        )
    }

    @Test
    fun `the fragment drops a leading charset meta and honours fragment markers`() {
        assertEquals("<b>x</b>", linuxHtmlFragment("$chromiumMeta<b>x</b>"))
        assertEquals("<b>x</b>", linuxHtmlFragment("<meta charset='utf-8'><b>x</b>"))
        assertEquals(
            "<i>y</i>",
            linuxHtmlFragment("$chromiumMeta<html><body><!--StartFragment--><i>y</i><!--EndFragment--></body></html>"),
        )
        assertEquals("<p>z</p>", linuxHtmlFragment("<p>z</p>"))
    }

    @Test
    fun `file lists use file triple-slash URIs, CRLF for uri-list and a copy header for GNOME`() {
        // These formats only exist on Linux: Unix paths are what UnixPath.toUri() percent-encodes
        // byte by byte; on Windows the path gains a drive and keeps non-ASCII characters as is.
        assumeTrue("Unix paths only", File.separatorChar == '/')
        val files = listOf(File("/tmp/a b.txt"), File("/tmp/é.txt"))
        assertEquals(
            "file:///tmp/a%20b.txt\r\nfile:///tmp/%C3%A9.txt\r\n",
            encodeUriList(files).toString(Charsets.UTF_8),
        )
        assertEquals(
            "copy\nfile:///tmp/a%20b.txt\nfile:///tmp/%C3%A9.txt",
            encodeGnomeCopiedFiles(files).toString(Charsets.UTF_8),
        )
        assertEquals(files, parseUriList(encodeUriList(files).toString(Charsets.UTF_8)))
    }

    @Test
    fun `uri lists skip comments, blank lines and remote URIs`() {
        val parsed = parseUriList("# comment\n\nhttps://example.com/x\nfile:///tmp/x\r\nfile:/tmp/y\n")
        assertEquals(listOf(File("/tmp/x"), File("/tmp/y")), parsed)
        assertTrue(parseUriList(null).isEmpty())
    }

    @Test
    fun `text targets include GTK's atoms and every text-plain variant`() {
        listOf("UTF8_STRING", "STRING", "TEXT", "COMPOUND_TEXT", "text/plain", "text/plain;charset=utf-8")
            .forEach { assertTrue(LinuxClipboardTargets.isText(it), it) }
        assertTrue(!LinuxClipboardTargets.isText("text/html"))
    }
}
