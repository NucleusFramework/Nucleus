package dev.nucleusframework.pdf

import androidx.compose.ui.graphics.ImageBitmap
import dev.nucleusframework.pdf.internal.ERR_FORMAT
import dev.nucleusframework.pdf.internal.ERR_PASSWORD
import dev.nucleusframework.pdf.internal.PdfiumLibrary
import dev.nucleusframework.pdf.internal.RENDER_ANNOTATIONS
import dev.nucleusframework.pdf.internal.RENDER_RGBA
import dev.nucleusframework.pdf.internal.cString
import dev.nucleusframework.pdf.internal.interopScope
import dev.nucleusframework.pdf.internal.pdfiumCharBoxes
import dev.nucleusframework.pdf.internal.pdfiumCharCount
import dev.nucleusframework.pdf.internal.pdfiumCloseDocument
import dev.nucleusframework.pdf.internal.pdfiumClosePage
import dev.nucleusframework.pdf.internal.pdfiumLink
import dev.nucleusframework.pdf.internal.pdfiumLinkCount
import dev.nucleusframework.pdf.internal.pdfiumLinkUri
import dev.nucleusframework.pdf.internal.pdfiumLoadPage
import dev.nucleusframework.pdf.internal.pdfiumMetaText
import dev.nucleusframework.pdf.internal.pdfiumOpenDocument
import dev.nucleusframework.pdf.internal.pdfiumPageCount
import dev.nucleusframework.pdf.internal.pdfiumPageHeight
import dev.nucleusframework.pdf.internal.pdfiumPageText
import dev.nucleusframework.pdf.internal.pdfiumPageWidth
import dev.nucleusframework.pdf.internal.pdfiumRenderPage
import dev.nucleusframework.pdf.internal.pdfiumTextRect
import dev.nucleusframework.pdf.internal.pdfiumTextRectCount
import dev.nucleusframework.pdf.internal.pdfiumTextRectText
import dev.nucleusframework.pdf.internal.renderImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Every PDFium call of the process. PDFium is not thread-safe, and neither is the FreeType
 * instance it shares between documents, so one document per thread is not enough: two
 * documents rendering at once corrupt FreeType's heap. Everything is serialized here.
 */
private val pdfiumDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)

/** [pdfiumDispatcher], for tests that call the C API directly. */
internal val pdfiumThread: CoroutineDispatcher get() = pdfiumDispatcher

/** Runs the fire-and-forget closes on [pdfiumDispatcher]. */
private val closeScope = CoroutineScope(SupervisorJob() + pdfiumDispatcher)

/**
 * A PDFium document on JVM, Android and iOS: one implementation over the NucleusPdf C API.
 * Only the way its `external fun`s reach C and the bitmap PDFium draws into differ per
 * platform. The handle is only touched on [pdfiumDispatcher].
 */
internal actual class PdfDocument private constructor(
    private var handle: Long,
    actual val pageCount: Int,
    actual val metadata: PdfMetadata,
) {
    actual suspend fun pageSize(pageIndex: Int): PageSize = withPage(pageIndex, PageSize(0f, 0f)) { pageSizeOf(it) }

    actual suspend fun renderPage(
        pageIndex: Int,
        widthPx: Int,
        heightPx: Int,
        quality: RenderQuality,
    ): ImageBitmap? {
        if (widthPx <= 0 || heightPx <= 0) return null
        return withPage(pageIndex, null) { page ->
            // PREVIEW skips annotations and form widgets to keep thumbnails cheap.
            val annotations = if (quality == RenderQuality.FULL) RENDER_ANNOTATIONS else 0
            try {
                renderImageBitmap(widthPx, heightPx) { pixels, stride, rgba ->
                    val flags = annotations or (if (rgba) RENDER_RGBA else 0)
                    pdfiumRenderPage(page, pixels, widthPx, heightPx, stride, flags) == 1
                }
            } catch (_: IllegalStateException) {
                null // The bitmap could not be allocated, or PDFium refused it.
            } catch (_: OutOfMemoryError) {
                null
            }
        }
    }

    actual suspend fun pageText(pageIndex: Int): String =
        // In UTF-16 units, which a character outside the BMP counts twice: ask for the length.
        withPage(pageIndex, "") { page -> readUtf16 { out, capacity -> pdfiumPageText(page, out, capacity) } }

    actual suspend fun pageTextLayout(pageIndex: Int): PageTextLayout =
        withPage(pageIndex, PageTextLayout.Empty) { page ->
            val rectCount = pdfiumTextRectCount(page)
            val rectBoxes = FloatArray(rectCount * BOX)
            val rectTexts =
                Array(rectCount) { index ->
                    val box = FloatArray(BOX)
                    interopScope { pdfiumTextRect(page, index, output(box)) }
                    box.copyInto(rectBoxes, index * BOX)
                    readUtf16 { out, capacity -> pdfiumTextRectText(page, index, out, capacity) }
                }
            val charCount = pdfiumCharCount(page)
            val codepoints = IntArray(charCount)
            val charBoxes = FloatArray(charCount * BOX)
            val written =
                if (charCount == 0) {
                    0
                } else {
                    interopScope { pdfiumCharBoxes(page, output(codepoints), output(charBoxes), charCount) }
                }
            PageTextLayout(
                pageIndex = pageIndex,
                pageSize = pageSizeOf(page),
                rectBoxes = rectBoxes,
                rectTexts = rectTexts,
                charCodepoints = if (written == charCount) codepoints else codepoints.copyOf(written),
                charBoxes = if (written == charCount) charBoxes else charBoxes.copyOf(written * BOX),
            )
        }

    actual suspend fun pageLinks(pageIndex: Int): PageLinks =
        withPage(pageIndex, PageLinks.Empty) { page ->
            val annotationLinks = ArrayList<PdfLink>()
            val webLinks = ArrayList<PdfLink>()
            for (index in 0 until pdfiumLinkCount(page)) {
                val box = FloatArray(BOX)
                val destPage = IntArray(1)
                val isWeb = IntArray(1)
                interopScope { pdfiumLink(page, index, output(box), output(destPage), output(isWeb)) }
                val uri = readUtf16 { out, capacity -> pdfiumLinkUri(page, index, out, capacity) }
                val link =
                    PdfLink(
                        left = box[0],
                        bottom = box[1],
                        right = box[2],
                        top = box[3],
                        uri = uri.ifEmpty { null },
                        destPageIndex = destPage[0],
                    )
                if (isWeb[0] != 0) webLinks += link else annotationLinks += link
            }
            buildPageLinks(pageIndex, pageSizeOf(page), annotationLinks, webLinks)
        }

    actual fun close() {
        closeScope.launch {
            val doc = handle
            handle = 0L
            // Pages first: they belong to the document.
            openPages.values.forEach(::pdfiumClosePage)
            openPages.clear()
            if (doc != 0L) pdfiumCloseDocument(doc)
        }
    }

    /**
     * The last pages used, still loaded (with their text page and links, which NucleusPdf
     * caches per page). A reader asks for a page's layout, then its links, then renders it:
     * building a text page is the expensive part (seconds for a hostile page, measured by the
     * fuzzer), so it is built once. Only touched on [pdfiumDispatcher]; access order = LRU.
     */
    private val openPages = LinkedHashMap<Int, Long>()

    /** Runs [block] on page [pageIndex] on the PDFium thread, or answers [unavailable]. */
    private suspend fun <T> withPage(
        pageIndex: Int,
        unavailable: T,
        block: (page: Long) -> T,
    ): T =
        withContext(pdfiumDispatcher) {
            val page = loadedPage(pageIndex)
            if (page == 0L) unavailable else block(page)
        }

    private fun loadedPage(pageIndex: Int): Long {
        val doc = handle
        if (doc == 0L || pageIndex !in 0 until pageCount) return 0L
        openPages.remove(pageIndex)?.let { page ->
            openPages[pageIndex] = page // Most recently used last.
            return page
        }
        val page = pdfiumLoadPage(doc, pageIndex)
        if (page == 0L) return 0L
        openPages[pageIndex] = page
        if (openPages.size > OPEN_PAGES) {
            val eldest = openPages.keys.first()
            openPages.remove(eldest)?.let(::pdfiumClosePage)
        }
        return page
    }

    internal companion object {
        private const val BOX = 4

        /** Pages kept loaded per document (see [openPages]). */
        private const val OPEN_PAGES = 4

        suspend fun open(
            bytes: ByteArray,
            password: String?,
        ): PdfDocument {
            // withContext drops its result when the caller is cancelled while the block runs:
            // the document the PDFium thread opened must then be closed here, or the native
            // document and its copy of the bytes leak. Hence the capture inside the block.
            var opened: PdfDocument? = null
            try {
                return withContext(pdfiumDispatcher) { openNow(bytes, password).also { opened = it } }
            } catch (e: CancellationException) {
                opened?.close()
                throw e
            }
        }

        /** Opens on the PDFium thread; never leaves a native document behind when it throws. */
        private fun openNow(
            bytes: ByteArray,
            password: String?,
        ): PdfDocument {
            PdfiumLibrary.ensureLoaded()
            val error = IntArray(1)
            // NucleusPdf_openDocument copies the bytes: the scope may free them on return.
            val doc = interopScope { pdfiumOpenDocument(input(bytes), bytes.size, cString(password), output(error)) }
            if (doc == 0L) throw openError(error[0])
            var opened = false
            try {
                fun meta(tag: String): String? =
                    readUtf16 { out, capacity -> interopScope { pdfiumMetaText(doc, cString(tag), out, capacity) } }
                        .ifEmpty { null }
                return PdfDocument(
                    handle = doc,
                    pageCount = pdfiumPageCount(doc),
                    metadata =
                        PdfMetadata(
                            title = meta("Title"),
                            author = meta("Author"),
                            subject = meta("Subject"),
                            keywords = meta("Keywords"),
                            creator = meta("Creator"),
                            producer = meta("Producer"),
                        ),
                ).also { opened = true }
            } finally {
                if (!opened) pdfiumCloseDocument(doc)
            }
        }

        private fun openError(code: Int): Exception =
            when (code) {
                ERR_PASSWORD -> PdfPasswordException()
                ERR_FORMAT -> PdfFormatException()
                else -> IllegalStateException("PDFium could not open the document (error $code)")
            }

        private fun pageSizeOf(page: Long): PageSize = PageSize(pdfiumPageWidth(page), pdfiumPageHeight(page))

        /**
         * Reads a UTF-16 string from a NucleusPdf call that copies up to `capacity` units into
         * `out` and returns the full length: asks for the length first, then for the text.
         */
        private inline fun readUtf16(read: (out: Long, capacity: Int) -> Int): String {
            val length = read(0L, 0)
            if (length <= 0) return ""
            val units = CharArray(length)
            interopScope { read(output(units), length) }
            return units.concatToString()
        }
    }
}

internal actual suspend fun openPdfDocument(
    bytes: ByteArray,
    password: String?,
): PdfDocument = PdfDocument.open(bytes, password)
