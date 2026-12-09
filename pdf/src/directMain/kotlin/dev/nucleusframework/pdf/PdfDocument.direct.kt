package dev.nucleusframework.pdf

import dev.nucleusframework.pdf.internal.PdfiumEngine
import dev.nucleusframework.pdf.internal.PdfiumOpenException
import dev.nucleusframework.pdfium.PdfiumMemory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The one thread every [PdfDocument] calls PDFium from. PDFium is not thread-safe, and neither
 * is the FreeType instance it shares between documents, so one thread per document is not
 * enough: two documents rendering at once corrupt FreeType's heap.
 *
 * Calls to the raw `dev.nucleusframework.pdfium` functions made alongside [PdfDocument]s must
 * run here too (`withContext(PdfiumDispatcher) { … }`).
 */
public val PdfiumDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)

/** Runs the fire-and-forget closes on [PdfiumDispatcher]. */
private val closeScope = CoroutineScope(SupervisorJob() + PdfiumDispatcher)

/**
 * A PDFium document on JVM, Android and iOS: the shared [PdfiumEngine], only ever touched on
 * [PdfiumDispatcher].
 */
public actual class PdfDocument private constructor(
    private val engine: PdfiumEngine,
) : AutoCloseable {
    public actual val pageCount: Int = engine.pageCount

    public actual val metadata: PdfMetadata = engine.metadata

    /** The size of page [pageIndex] in points; zero for a page that does not exist or a closed document. */
    public actual suspend fun pageSize(pageIndex: Int): PageSize = onPdfium { engine.pageSize(pageIndex) }

    /** Page [pageIndex] at [widthPx] × [heightPx] pixels, or null when it cannot be rendered. */
    public actual suspend fun renderPage(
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
                if (!engine.render(
                        pageIndex,
                        pixels,
                        widthPx,
                        heightPx,
                        widthPx * BYTES_PER_PIXEL,
                        quality == RenderQuality.FULL,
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

    /**
     * Renders page [pageIndex] straight into memory [render] owns, with no copy: [render] gets a
     * function that draws the page at an address (`pixels`, `stride` bytes per row, R,G,B,A when
     * `rgba`, else B,G,R,A) and returns whether it did. Runs on [PdfiumDispatcher]; null when the
     * document is closed.
     */
    @InternalNucleusPdfApi
    public suspend fun <T : Any> renderPageInto(
        pageIndex: Int,
        widthPx: Int,
        heightPx: Int,
        quality: RenderQuality,
        render: (draw: (pixels: Long, stride: Int, rgba: Boolean) -> Boolean) -> T?,
    ): T? =
        onPdfium {
            if (engine.isClosed) return@onPdfium null
            render { pixels, stride, rgba ->
                engine.render(pageIndex, pixels, widthPx, heightPx, stride, quality == RenderQuality.FULL, rgba)
            }
        }

    /** The text of page [pageIndex], as PDFium extracts it; empty when there is none. */
    public actual suspend fun pageText(pageIndex: Int): String = onPdfium { engine.pageText(pageIndex) }

    /** The characters and line rectangles of page [pageIndex] with their boxes. */
    public actual suspend fun pageTextLayout(pageIndex: Int): PageTextLayout =
        onPdfium { engine.pageTextLayout(pageIndex) }

    /** The links of page [pageIndex]: annotations and URLs detected in the text. */
    public actual suspend fun pageLinks(pageIndex: Int): PageLinks = onPdfium { engine.pageLinks(pageIndex) }

    actual override fun close() {
        closeScope.launch { engine.close() }
    }

    private suspend inline fun <T> onPdfium(crossinline block: () -> T): T = withContext(PdfiumDispatcher) { block() }

    internal companion object {
        suspend fun open(
            bytes: ByteArray,
            password: String?,
        ): PdfDocument {
            // withContext drops its result when the caller is cancelled while the block runs:
            // the document the PDFium thread opened must then be closed here, or the native
            // document and its copy of the bytes leak. Hence the capture inside the block.
            var opened: PdfDocument? = null
            try {
                return withContext(PdfiumDispatcher) {
                    val engine =
                        try {
                            PdfiumEngine.open(bytes, password)
                        } catch (
                            @Suppress("SwallowedException") e: PdfiumOpenException,
                        ) {
                            // The code is all there is to it: mapped to the public exceptions.
                            throw openError(e.code)
                        }
                    PdfDocument(engine).also { opened = it }
                }
            } catch (e: CancellationException) {
                opened?.close()
                throw e
            }
        }
    }
}

/** Opens [bytes] as a PDF document; see the common declaration for the errors it throws. */
public actual suspend fun openPdfDocument(
    bytes: ByteArray,
    password: String?,
): PdfDocument = PdfDocument.open(bytes, password)

private const val BYTES_PER_PIXEL = 4
