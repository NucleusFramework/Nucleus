package dev.nucleusframework.pdfium

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PdfiumSmokeTest {
    @Test
    fun opensADocumentThroughTheGeneratedBindings() {
        PdfiumLibrary.ensureLoaded()
        FPDF_InitLibrary()
        val pdf = PDF.encodeToByteArray()
        val bytes = PdfiumMemory.alloc(pdf.size)
        PdfiumMemory.write(bytes, pdf)
        val doc = FPDF_LoadMemDocument64(bytes, pdf.size.toLong(), 0L)
        assertTrue(doc != 0L, "FPDF_GetLastError=${FPDF_GetLastError()}")
        assertEquals(1, FPDF_GetPageCount(doc))
        val page = FPDF_LoadPage(doc, 0)
        assertEquals(200f, FPDF_GetPageWidthF(page))
        assertEquals(100f, FPDF_GetPageHeightF(page))
        FPDF_ClosePage(page)
        FPDF_CloseDocument(doc)
        PdfiumMemory.free(bytes)
        assertEquals(FPDF_ERR_SUCCESS, 0)
    }

    private companion object {
        val PDF =
            "%PDF-1.1\n1 0 obj<</Type/Catalog/Pages 2 0 R>>endobj\n" +
                "2 0 obj<</Type/Pages/Kids[3 0 R]/Count 1>>endobj\n" +
                "3 0 obj<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 100]>>endobj\n" +
                "trailer<</Root 1 0 R>>\n%%EOF\n"
    }
}
