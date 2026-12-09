package dev.nucleusframework.pdfium

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The generated callback structs, end to end through libnucleus_pdfium's trampolines. */
class PdfiumCallbacksTest {
    private val pdf =
        (
            "%PDF-1.1\n1 0 obj<</Type/Catalog/Pages 2 0 R>>endobj\n" +
                "2 0 obj<</Type/Pages/Kids[3 0 R]/Count 1>>endobj\n" +
                "3 0 obj<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 100]>>endobj\n" +
                "trailer<</Root 1 0 R>>\n%%EOF\n"
        ).encodeToByteArray()

    @BeforeTest
    fun init() {
        PdfiumLibrary.ensureLoaded()
        FPDF_InitLibrary()
    }

    @AfterTest
    fun noLeak() {
        assertEquals(0, PdfiumCallbacks.registeredCount)
    }

    @Test
    fun layoutsMatchTheCAbi() {
        // sizeof() printed by a C program against the same headers (LP64).
        assertEquals(24, FPDF_FILEACCESS.SIZE)
        assertEquals(16, FPDF_FILEWRITE.SIZE)
        assertEquals(24, FS_MATRIX.SIZE)
        assertEquals(16, FPDF_SYSTEMTIME.SIZE)
        assertEquals(280, FPDF_FORMFILLINFO.SIZE)
        assertEquals(104, IPDF_JSPLATFORM.SIZE)
        assertEquals(72, FPDF_SYSFONTINFO.SIZE)
        assertEquals(56, FPDF_FILEHANDLER.SIZE)
        assertEquals(56, FPDF_LIBRARY_CONFIG.SIZE)
        assertEquals(28, FPDF_IMAGEOBJ_METADATA.SIZE)
        assertEquals(16, FX_FILEAVAIL.SIZE)
        assertEquals(24, IFSDK_PAUSE.SIZE)
        assertEquals(32, FS_QUADPOINTSF.SIZE)
        assertEquals(32, FPDF_COLORSCHEME.SIZE)
    }

    @Test
    fun loadsThroughFileAccessAndSavesThroughFileWrite() {
        val reads = ArrayList<Long>()
        val access =
            FPDF_FILEACCESS.create(
                FPDF_FILEACCESSHandler().apply {
                    m_GetBlock = { _, position, buffer, size ->
                        reads += position
                        PdfiumMemory.write(buffer, pdf, position.toInt(), size.toInt())
                        1
                    }
                },
            )
        access.m_FileLen = pdf.size.toLong()
        val doc = FPDF_LoadCustomDocument(access.pointer, 0L)
        assertTrue(doc != 0L, "FPDF_GetLastError=${FPDF_GetLastError()}")
        assertTrue(reads.isNotEmpty())
        assertEquals(1, FPDF_GetPageCount(doc))

        val saved = ArrayList<Byte>()
        val writer =
            FPDF_FILEWRITE.create(
                FPDF_FILEWRITEHandler().apply {
                    WriteBlock = { _, data, size ->
                        saved += PdfiumMemory.readBytes(data, size.toInt()).toList()
                        1
                    }
                },
            )
        writer.version = 1
        assertEquals(1, FPDF_SaveAsCopy(doc, writer.pointer, 0))
        writer.release()
        FPDF_CloseDocument(doc)
        access.release()

        val bytes = saved.toByteArray()
        assertTrue(bytes.decodeToString().startsWith("%PDF"))
        PdfiumMemory.withAlloc(bytes.size) { copy ->
            PdfiumMemory.write(copy, bytes)
            val reopened = FPDF_LoadMemDocument64(copy, bytes.size.toLong(), 0L)
            assertEquals(1, FPDF_GetPageCount(reopened))
            FPDF_CloseDocument(reopened)
        }
    }

    @Test
    fun anExceptionInACallbackReachesOnErrorAndReturnsZero() {
        val errors = ArrayList<Throwable>()
        PdfiumCallbacks.onError = { errors += it }
        val access =
            FPDF_FILEACCESS.create(FPDF_FILEACCESSHandler().apply { m_GetBlock = { _, _, _, _ -> error("boom") } })
        access.m_FileLen = pdf.size.toLong()
        assertEquals(0L, FPDF_LoadCustomDocument(access.pointer, 0L))
        access.release()
        PdfiumCallbacks.onError = {}
        assertTrue(errors.isNotEmpty() && errors.all { it.message == "boom" })
    }

    @Test
    fun invokersCallNativeFunctionPointers() {
        // A struct whose WriteBlock is our own trampoline, called back through the invoker.
        val seen = ArrayList<ByteArray>()
        val writer =
            FPDF_FILEWRITE.create(
                FPDF_FILEWRITEHandler().apply {
                    WriteBlock = { _, data, size ->
                        seen += PdfiumMemory.readBytes(data, size.toInt())
                        7
                    }
                },
            )
        PdfiumMemory.withAlloc(3) { data ->
            PdfiumMemory.write(data, byteArrayOf(1, 2, 3))
            assertEquals(7, writer.invokeWriteBlock(data, 3))
        }
        writer.release()
        assertContentEquals(byteArrayOf(1, 2, 3), seen.single())
    }

    @Test
    fun formFillEnvironmentCallsBack() {
        val doc =
            PdfiumMemory.alloc(pdf.size).let { bytes ->
                PdfiumMemory.write(bytes, pdf)
                FPDF_LoadMemDocument64(bytes, pdf.size.toLong(), 0L)
            }
        var released = 0
        val info = FPDF_FORMFILLINFO.create(FPDF_FORMFILLINFOHandler().apply { Release = { released++ } })
        info.version = 1
        val form = FPDFDOC_InitFormFillEnvironment(doc, info.pointer)
        assertTrue(form != 0L)
        FPDFDOC_ExitFormFillEnvironment(form)
        FPDF_CloseDocument(doc)
        info.release()
        assertEquals(1, released)
    }

    @Test
    fun unsupportedFeatureHandlerIsInstalled() {
        val info = UNSUPPORT_INFO.create(UNSUPPORT_INFOHandler().apply { FSDK_UnSupport_Handler = { _, _ -> } })
        info.version = 1
        assertEquals(1, FSDK_SetUnSpObjProcessHandler(info.pointer))
        FSDK_SetUnSpObjProcessHandler(0L)
        info.release()
    }
}
