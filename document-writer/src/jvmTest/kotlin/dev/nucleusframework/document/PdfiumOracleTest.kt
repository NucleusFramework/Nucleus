package dev.nucleusframework.document

import dev.nucleusframework.pdf.PdfBookmark
import dev.nucleusframework.pdf.openPdfDocument
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** PDFium opens, reads and renders whatever random programs write, and finds in it what they put. */
class PdfiumOracleTest {
    @Test
    fun pdfiumReadsWhateverIsWritten() =
        Fuzz.run("programs to PDFium", 400) { random ->
            val made = ProgramFuzzer(random).run()
            // Kept if PDFium brings the process down
            File("build/fuzz-current.pdf").writeBytes(made.pdf)
            runBlocking {
                openPdfDocument(made.pdf).use { document ->
                    assertEquals(made.pageCount, document.pageCount)
                    assertTrue(assertNotNull(document.info()).hasValidCrossReferenceTable)

                    fun count(entries: List<PdfBookmark>): Int = entries.sumOf { 1 + count(it.children) }
                    assertEquals(made.outlineCount, count(document.outline()))
                    for (page in 0 until document.pageCount) {
                        document.pageText(page)
                        assertNotNull(document.renderPage(page, 60, 60))
                        assertEquals(made.linksPerPage[page], document.annotations(page).size)
                    }
                }
            }
        }
}
