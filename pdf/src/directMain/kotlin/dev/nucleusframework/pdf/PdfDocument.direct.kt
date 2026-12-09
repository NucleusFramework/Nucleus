package dev.nucleusframework.pdf

import dev.nucleusframework.pdf.internal.PdfiumEngine
import dev.nucleusframework.pdf.internal.PdfiumOpenException
import dev.nucleusframework.pdf.internal.execute
import dev.nucleusframework.pdf.internal.executeBytes
import dev.nucleusframework.pdfium.PdfiumMemory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement

/**
 * The one thread every [PdfDocument] calls PDFium from. PDFium is not thread-safe, and neither
 * is the FreeType instance it shares between documents, so one thread per document is not
 * enough: two documents rendering at once corrupt FreeType's heap.
 *
 * Calls to the raw `dev.nucleusframework.pdfium` functions made alongside [PdfDocument]s must
 * run here too (`withContext(PdfiumDispatcher) { … }`, or [withPdfiumHandles]).
 */
public val PdfiumDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)

/** Runs the fire-and-forget closes on [PdfiumDispatcher]. */
private val closeScope = CoroutineScope(SupervisorJob() + PdfiumDispatcher)

private suspend inline fun <T> onPdfium(crossinline block: () -> T): T = withContext(PdfiumDispatcher) { block() }

/** A PDFium document on JVM, Android and iOS: the shared [PdfiumEngine], only touched on [PdfiumDispatcher]. */
internal class DirectPdfBackend(
    val engine: PdfiumEngine,
) : PdfBackend {
    override val id: Int = engine.id

    override suspend fun pageSize(pageIndex: Int): PageSize = onPdfium { engine.pageSize(pageIndex) }

    override suspend fun renderPage(
        pageIndex: Int,
        widthPx: Int,
        heightPx: Int,
        quality: RenderQuality,
    ): PdfBitmap? {
        if (widthPx <= 0 || heightPx <= 0 || widthPx.toLong() * heightPx * BYTES_PER_PIXEL > Int.MAX_VALUE) return null
        val size = widthPx * heightPx * BYTES_PER_PIXEL
        return onPdfium {
            val pixels = PdfiumMemory.alloc(size)
            if (pixels == 0L) return@onPdfium null
            try {
                val full = quality == RenderQuality.FULL
                if (!engine.render(
                        pageIndex,
                        pixels,
                        widthPx,
                        heightPx,
                        widthPx * BYTES_PER_PIXEL,
                        full,
                        rgba = true,
                    )
                ) {
                    return@onPdfium null
                }
                PdfBitmap(widthPx, heightPx, ByteArray(size).also { PdfiumMemory.read(pixels, it) })
            } finally {
                PdfiumMemory.free(pixels)
            }
        }
    }

    override suspend fun pageText(pageIndex: Int): String = onPdfium { engine.pageText(pageIndex) }

    override suspend fun pageTextLayout(pageIndex: Int): PageTextLayout = onPdfium { engine.pageTextLayout(pageIndex) }

    override suspend fun pageLinks(pageIndex: Int): PageLinks = onPdfium { engine.pageLinks(pageIndex) }

    override suspend fun call(request: PdfRequest): JsonElement = onPdfium { engine.execute(request) }

    override suspend fun callBytes(request: PdfRequest): ByteArray? = onPdfium { engine.executeBytes(request) }

    override fun close() {
        closeScope.launch { engine.close() }
    }
}

/**
 * Renders page [pageIndex] straight into memory [render] owns, with no copy: [render] gets a
 * function that draws the page at an address (`pixels`, `stride` bytes per row, R,G,B,A when
 * `rgba`, else B,G,R,A) and returns whether it did. Runs on [PdfiumDispatcher]; null when the
 * document is closed.
 */
@InternalNucleusPdfApi
public suspend fun <T : Any> PdfDocument.renderPageInto(
    pageIndex: Int,
    widthPx: Int,
    heightPx: Int,
    quality: RenderQuality,
    render: (draw: (pixels: Long, stride: Int, rgba: Boolean) -> Boolean) -> T?,
): T? {
    val engine = (backend as DirectPdfBackend).engine
    return onPdfium {
        if (engine.isClosed) return@onPdfium null
        render { pixels, stride, rgba ->
            engine.render(pageIndex, pixels, widthPx, heightPx, stride, quality == RenderQuality.FULL, rgba)
        }
    }
}

/**
 * Runs [block] on [PdfiumDispatcher] with this document's raw PDFium handles, for the generated
 * `dev.nucleusframework.pdfium` functions [PdfDocument] does not wrap: `document` is its
 * `FPDF_DOCUMENT`, `form` its `FPDF_FORMHANDLE` (0 when PDFium refused the form environment).
 * Both are 0 once the document is closed. Do not close them, nor keep them past [block]; pages
 * [block] loads are its own to close. Call [refreshAfterRawEdit] after changing pages.
 */
public suspend fun <T> PdfDocument.withPdfiumHandles(block: (document: Long, form: Long) -> T): T {
    val engine = (backend as DirectPdfBackend).engine
    return onPdfium { block(engine.doc, if (engine.isClosed) 0L else engine.form) }
}

/**
 * Drops every page the document has cached and reads its page count again: what raw calls in
 * [withPdfiumHandles] that add, remove or change pages need before the next render.
 */
public suspend fun PdfDocument.refreshAfterRawEdit() {
    val engine = (backend as DirectPdfBackend).engine
    val count =
        onPdfium {
            if (!engine.isClosed) engine.pagesChanged()
            engine.pageCount
        }
    syncPageCount(count)
}

private suspend fun wrap(open: () -> PdfiumEngine): PdfDocument {
    // withContext drops its result when the caller is cancelled while the block runs: the
    // document the PDFium thread opened must then be closed here, or the native document and its
    // copy of the bytes leak. Hence the capture inside the block.
    var opened: PdfDocument? = null
    try {
        return withContext(PdfiumDispatcher) {
            val engine =
                try {
                    open()
                } catch (
                    @Suppress("SwallowedException") e: PdfiumOpenException,
                ) {
                    // The code is all there is to it: mapped to the public exceptions.
                    throw openError(e.code)
                }
            PdfDocument(DirectPdfBackend(engine), engine.pageCount, engine.metadata).also { opened = it }
        }
    } catch (e: CancellationException) {
        opened?.close()
        throw e
    }
}

/** Opens [bytes] as a PDF document; see the common declaration for the errors it throws. */
public actual suspend fun openPdfDocument(
    bytes: ByteArray,
    password: String?,
): PdfDocument = wrap { PdfiumEngine.open(bytes, password) }

/** A new, empty document. */
public actual suspend fun createPdfDocument(): PdfDocument = wrap { PdfiumEngine.create() }

private const val BYTES_PER_PIXEL = 4
