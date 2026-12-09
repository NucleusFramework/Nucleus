package dev.nucleusframework.pdf

import dev.nucleusframework.pdfium.FPDFPage_New
import dev.nucleusframework.pdfium.FPDF_CloseDocument
import dev.nucleusframework.pdfium.FPDF_ClosePage
import dev.nucleusframework.pdfium.FPDF_CreateNewDocument
import dev.nucleusframework.pdfium.FPDF_FILEWRITE
import dev.nucleusframework.pdfium.FPDF_FILEWRITEHandler
import dev.nucleusframework.pdfium.FPDF_GetPageCount
import dev.nucleusframework.pdfium.FPDF_InitLibrary
import dev.nucleusframework.pdfium.FPDF_NO_INCREMENTAL
import dev.nucleusframework.pdfium.FPDF_SaveAsCopy
import dev.nucleusframework.pdfium.FS_RECTF
import dev.nucleusframework.pdfium.PdfiumCallbacks
import dev.nucleusframework.pdfium.PdfiumMemory
import dev.nucleusframework.pdfium.PdfiumWasm
import dev.nucleusframework.pdfium.readBytes
import dev.nucleusframework.pdfium.withAlloc
import kotlinx.coroutines.await
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The raw `:pdfium` bindings on the page's own pdfium.wasm (PdfiumWasm.load), callbacks
 * included: the path an app takes for what PdfDocument does not wrap.
 */
class PdfiumRawWebTest {
    @Test
    fun savesADocumentThroughAJsCallback() =
        runTest {
            PdfiumWasm.load().await()
            FPDF_InitLibrary()
            val doc = FPDF_CreateNewDocument()
            FPDF_ClosePage(FPDFPage_New(doc, 0, 100.0, 50.0))
            assertEquals(1, FPDF_GetPageCount(doc))

            val out = ArrayList<Byte>()
            val writer =
                FPDF_FILEWRITE.create(
                    FPDF_FILEWRITEHandler().apply {
                        WriteBlock = { _, data, size ->
                            out += PdfiumMemory.readBytes(data, size.toInt()).toList()
                            1
                        }
                    },
                )
            writer.version = 1
            assertEquals(1, FPDF_SaveAsCopy(doc, writer.pointer, FPDF_NO_INCREMENTAL.toLong()))
            assertTrue(out.toByteArray().decodeToString().startsWith("%PDF"))

            // A function pointer called from Kotlin: the trampoline PDFium was given.
            val seen = ArrayList<ByteArray>()
            val probe =
                FPDF_FILEWRITE.create(
                    FPDF_FILEWRITEHandler().apply {
                        WriteBlock =
                            { _, d, n ->
                                seen += PdfiumMemory.readBytes(d, n.toInt())
                                5
                            }
                    },
                )
            PdfiumMemory.withAlloc(2) { p ->
                PdfiumMemory.write(p, byteArrayOf(4, 2))
                assertEquals(5, probe.invokeWriteBlock(p, 2))
            }
            assertContentEquals(byteArrayOf(4, 2), seen.single())
            probe.release()
            writer.release()
            FPDF_CloseDocument(doc)
            assertEquals(0, PdfiumCallbacks.registeredCount)
            // wasm32 layouts: 4-byte pointers and `unsigned long`.
            assertEquals(8, FPDF_FILEWRITE.SIZE)
            assertEquals(16, FS_RECTF.SIZE)
        }
}
