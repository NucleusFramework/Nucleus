package dev.nucleusframework.window.tao.clipboard

import kotlin.test.Test
import kotlin.test.assertEquals

class TaoMacOsClipboardFormatsTest {
    @Test
    fun `html without a charset is declared utf-8 the way Chromium writes it`() {
        val written = encodeMacOsHtml("<b>café 👋</b>").toString(Charsets.UTF_8)
        assertEquals("<meta charset='utf-8'><b>café 👋</b>", written)
    }

    @Test
    fun `html that declares a charset is written unchanged`() {
        val html = "<html><head><meta http-equiv=\"Content-Type\" content=\"text/html; charset=UTF-8\"></head></html>"
        assertEquals(html, encodeMacOsHtml(html).toString(Charsets.UTF_8))
    }

    @Test
    fun `the fragment drops Chromium's prefix and honours fragment markers`() {
        assertEquals("<b>x</b>", macOsHtmlFragment("<meta charset='utf-8'><b>x</b>"))
        assertEquals(
            "<i>y</i>",
            macOsHtmlFragment("<html><body><!--StartFragment--><i>y</i><!--EndFragment--></body></html>"),
        )
        assertEquals("<p>z</p>", macOsHtmlFragment("<p>z</p>"))
    }
}
