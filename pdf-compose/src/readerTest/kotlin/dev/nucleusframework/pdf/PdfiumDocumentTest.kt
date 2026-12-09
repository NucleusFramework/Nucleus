package dev.nucleusframework.pdf

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The shared PDFium document (src/pdfiumMain) end to end on the JVM: Kotlin externals, JNI
 * forwarders, the NucleusPdf C API and the real bblanchon PDFium, on a generated document.
 */
class PdfiumDocumentTest {
    @Test
    fun opensTheDocumentAndReadsItsMetadata() =
        runTest {
            val doc = openPdfDocument(TestPdf.bytes, null)
            try {
                assertEquals(2, doc.pageCount)
                // Outside the BMP: a surrogate pair the old NewStringUTF path mangled.
                assertEquals("Nucleus 📄 Test", doc.metadata.title)
                assertEquals("Nucleus", doc.metadata.author)
                assertNull(doc.metadata.subject)
                assertEquals(PageSize(612f, 792f), doc.pageSize(0))
                assertEquals(PageSize(300f, 400f), doc.pageSize(1))
            } finally {
                doc.close()
            }
        }

    @Test
    fun extractsTextAndItsGeometry() =
        runTest {
            val doc = openPdfDocument(TestPdf.bytes, null)
            try {
                val text = doc.pageText(0)
                assertTrue("Hello PDFium" in text, text)
                assertTrue("https://example.com/docs" in text, text)

                val layout = doc.pageTextLayout(0)
                assertEquals(text.length, layout.charCount)
                val h = text.indexOf('H')
                assertEquals('H'.code, layout.codepoint(h))
                // "Hello PDFium" is drawn at x = 72, y = 700 in 24 pt Helvetica.
                assertTrue(layout.charLeft(h) in 70f..76f, "left ${layout.charLeft(h)}")
                assertTrue(layout.charBottom(h) in 695f..705f, "bottom ${layout.charBottom(h)}")
                assertTrue(layout.rectCount >= 2)
                assertTrue((0 until layout.rectCount).any { "Hello PDFium" in layout.text(it) })
            } finally {
                doc.close()
            }
        }

    @Test
    fun extractsAnnotationAndTextLinks() =
        runTest {
            val doc = openPdfDocument(TestPdf.bytes, null)
            try {
                val links = doc.pageLinks(0).links
                val uri = links.single { it.uri == "https://nucleusframework.dev" }
                assertEquals(72f, uri.left)
                assertEquals(500f, uri.bottom)
                val goTo = links.single { it.destPageIndex == 1 }
                assertNull(goTo.uri)
                // Detected in the text, not covered by an annotation.
                assertTrue(links.any { it.uri == "https://example.com/docs" }, links.toString())
            } finally {
                doc.close()
            }
        }

    @Test
    fun rendersIntoTheBitmapWithoutACopy() =
        runTest {
            val doc = openPdfDocument(TestPdf.bytes, null)
            try {
                val bitmap = assertNotNull(doc.renderPage(1, 300, 400, RenderQuality.FULL))
                assertEquals(300, bitmap.width)
                val pixels = bitmap.toPixelMap()
                assertEquals(Color.White, pixels[5, 5])
                // Page 2 is a filled red square at (50, 50)–(250, 250) in points: PDF origin
                // is bottom-left, so its centre lands at (150, 250) in the bitmap.
                assertEquals(Color.Red, pixels[150, 250])
                val preview = assertNotNull(doc.renderPage(1, 30, 40, RenderQuality.PREVIEW))
                assertEquals(40, preview.height)
            } finally {
                doc.close()
            }
        }

    @Test
    fun refusedBytesThrowInsteadOfAbortingTheProcess() =
        runTest {
            assertFailsWith<PdfFormatException> {
                openPdfDocument("definitely not a pdf".encodeToByteArray(), null)
            }
        }

    @Test
    fun theStateReportsAnInvalidDocument() =
        runTest {
            val state = PdfReaderState()
            state.open("definitely not a pdf".encodeToByteArray())
            assertIs<PdfError.InvalidFormat>(state.error)
            assertEquals(0, state.pageCount)
            state.open(TestPdf.bytes)
            assertNull(state.error)
            assertEquals(2, state.pageCount)
            state.dispose()
        }

    @Test
    fun aClosedDocumentAnswersEmpty() =
        runTest {
            val doc = openPdfDocument(TestPdf.bytes, null)
            doc.close()
            // close() is queued on the PDFium thread, ahead of this call.
            assertEquals(PageSize(0f, 0f), doc.pageSize(0))
            assertEquals("", doc.pageText(0))
        }

    @Test
    fun textOutsideTheBmpKeepsItsSurrogatesAndItsIndices() =
        runTest {
            val doc = openPdfDocument(NonBmpPdf.bytes, null)
            try {
                // "ABA" drawn with a font whose ToUnicode maps 'B' to U+1F4C4.
                val text = doc.pageText(0)
                assertEquals("A📄A", text)
                val layout = doc.pageTextLayout(0)
                val chars = (0 until layout.charCount).map { layout.codepoint(it) }
                // PDFium indexes UTF-16 units: the emoji is its two surrogates, in order.
                assertEquals(listOf(0x41, 0xD83D, 0xDCC4, 0x41), chars, chars.map { it.toString(16) }.toString())
            } finally {
                doc.close()
            }
        }
}
