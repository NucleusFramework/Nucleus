package dev.nucleusframework.pdf.internal

import dev.nucleusframework.pdfium.FPDFDOC_ExitFormFillEnvironment
import dev.nucleusframework.pdfium.FPDFDOC_InitFormFillEnvironment
import dev.nucleusframework.pdfium.FPDF_ClosePage
import dev.nucleusframework.pdfium.FPDF_FORMFILLINFO
import dev.nucleusframework.pdfium.FPDF_FORMFILLINFOHandler
import dev.nucleusframework.pdfium.FPDF_LoadPage
import dev.nucleusframework.pdfium.PdfiumMemory
import dev.nucleusframework.pdfium.readCString
import dev.nucleusframework.pdfium.readWideString

/**
 * A document's form fill environment and the state its callbacks report: the pages PDFium asks
 * to repaint, value changes, the actions it asks the viewer to run. Collected while an event is
 * dispatched, then read and reset by [drain].
 */
internal class PdfiumForms(
    private val engine: PdfiumEngine,
) {
    private var info: FPDF_FORMFILLINFO? = null

    /** `FPDF_FORMHANDLE`, 0 when PDFium refused the environment. */
    var handle: Long = 0L
        private set

    /** The page the event being dispatched is for: `FFI_GetCurrentPage`. */
    var currentPage: Long = 0L

    private val invalidated = LinkedHashSet<Int>()
    private val uris = ArrayList<String>()
    private var changed = false
    private var goToPage = -1
    private var cursor = 0

    /** Pages `FFI_GetPage` loaded for scripts; closed with the environment. */
    private val scriptPages = HashMap<Int, Long>()

    fun open() {
        val handler =
            FPDF_FORMFILLINFOHandler().apply {
                FFI_Invalidate = { _, page, _, _, _, _ ->
                    val index = engine.openPageIndex(page)
                    if (index >= 0) invalidated += index
                }
                FFI_OnChange = { _ -> changed = true }
                FFI_SetCursor = { _, type -> cursor = type }
                FFI_SetTimer = { _, _, _ -> 0 } // no caret blink: a viewer repaints on events
                FFI_GetCurrentPage = { _, _ -> currentPage }
                FFI_GetPage = { _, _, index ->
                    engine.page(index)?.handle ?: scriptPages.getOrPut(index) { FPDF_LoadPage(engine.doc, index) }
                }
                FFI_GetRotation = { _, _ -> 0 }
                FFI_DoURIAction = { _, uri -> cString(uri)?.let { uris += it } }
                FFI_DoURIActionWithKeyboardModifier = { _, uri, _ -> cString(uri)?.let { uris += it } }
                FFI_GotoURL = { _, _, url -> wideString(url)?.let { uris += it } }
                FFI_DoGoToAction = { _, page, _, _, _ -> goToPage = page }
            }
        val struct = FPDF_FORMFILLINFO.create(handler)
        struct.version = 2
        info = struct
        handle = FPDFDOC_InitFormFillEnvironment(engine.doc, struct.pointer)
    }

    fun close() {
        if (handle != 0L) FPDFDOC_ExitFormFillEnvironment(handle)
        handle = 0L
        scriptPages.values.forEach { if (it != 0L) FPDF_ClosePage(it) }
        scriptPages.clear()
        info?.release()
        info = null
    }

    /** What the callbacks reported since the last drain. */
    class Report(
        val invalidated: List<Int>,
        val changed: Boolean,
        val uris: List<String>,
        val goToPage: Int,
        val cursor: Int,
    )

    fun drain(): Report =
        Report(invalidated.toList(), changed, uris.toList(), goToPage, cursor).also {
            invalidated.clear()
            uris.clear()
            changed = false
            goToPage = -1
        }

    private fun cString(pointer: Long): String? = PdfiumMemory.readCString(pointer, MAX_URI).ifEmpty { null }

    private fun wideString(pointer: Long): String? = PdfiumMemory.readWideString(pointer, MAX_URI).ifEmpty { null }

    private companion object {
        const val MAX_URI = 8192
    }
}
