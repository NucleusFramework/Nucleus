@file:OptIn(ExperimentalWasmJsInterop::class)
@file:Suppress("MatchingDeclarationName")

package dev.nucleusframework.pdf

import org.khronos.webgl.ArrayBuffer
import kotlin.coroutines.cancellation.CancellationException
import kotlin.js.ExperimentalWasmJsInterop

/**
 * The web (js + wasmJs) `PdfDocument`: pdfium.wasm runs in a dedicated Web Worker
 * (`pdfium_worker.mjs`, this module's own js build: the same `PdfiumEngine` as JVM, Android and
 * iOS), spawned by `pdfium_glue.mjs`, so the page's main thread stays free to paint while a
 * render is in flight. Everything here is a thin [awaitTyped] bridge from Kotlin suspension
 * onto the RPC promises the worker returns.
 */
internal class WebPdfBackend(
    private val docPtr: Int,
) : PdfBackend {
    override val id: Int get() = docPtr

    override suspend fun pageSize(pageIndex: Int): PageSize {
        val r = pageSize(docPtr, pageIndex).awaitTyped<PageSizeResult>()
        return PageSize(r.widthPoints, r.heightPoints)
    }

    override suspend fun renderPage(
        pageIndex: Int,
        widthPx: Int,
        heightPx: Int,
        quality: RenderQuality,
    ): PdfBitmap? {
        val pixels = render(pageIndex, widthPx, heightPx, quality.toFlags() or FPDF_REVERSE_BYTE_ORDER) ?: return null
        return PdfBitmap(widthPx, heightPx, pixels.toByteArray())
    }

    suspend fun renderBuffer(
        pageIndex: Int,
        widthPx: Int,
        heightPx: Int,
        quality: RenderQuality,
    ): ArrayBuffer? = render(pageIndex, widthPx, heightPx, quality.toFlags())

    private suspend fun render(
        pageIndex: Int,
        widthPx: Int,
        heightPx: Int,
        flags: Int,
    ): ArrayBuffer? {
        if (widthPx <= 0 || heightPx <= 0) return null
        return try {
            renderPage(docPtr, pageIndex, widthPx, heightPx, flags).awaitTyped<RenderResult>().pixels
        } catch (e: CancellationException) {
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught") _: Throwable,
        ) {
            // Closed document, page that does not load, bitmap PDFium could not allocate.
            null
        }
    }

    override suspend fun pageText(pageIndex: Int): String = pageText(docPtr, pageIndex).awaitTyped<TextResult>().text

    override suspend fun pageTextLayout(pageIndex: Int): PageTextLayout {
        val r = pageTextLayout(docPtr, pageIndex).awaitTyped<TextLayoutResult>()
        val size = PageSize(r.widthPoints, r.heightPoints)
        val rectBoxes = r.rectBoxes.toSharedFloatArray()
        val rectTexts = Array(r.rectTexts.length) { i -> r.rectTexts[i]?.toString().orEmpty() }
        val charCodepoints = r.charCodepoints.toSharedIntArray()
        val charBoxes = r.charBoxes.toSharedFloatArray()
        return PageTextLayout(pageIndex, size, rectBoxes, rectTexts, charCodepoints, charBoxes)
    }

    override suspend fun pageLinks(pageIndex: Int): PageLinks {
        val r = pageLinks(docPtr, pageIndex).awaitTyped<PageLinksResult>()
        val size = PageSize(r.widthPoints, r.heightPoints)
        val boxes = r.boxes.toSharedFloatArray()
        val destPages = r.destPages.toSharedIntArray()
        val annotationLinks = ArrayList<PdfLink>(r.annotCount)
        val webLinks = ArrayList<PdfLink>()
        for (i in 0 until destPages.size) {
            val link =
                PdfLink(
                    left = boxes[i * 4],
                    bottom = boxes[i * 4 + 1],
                    right = boxes[i * 4 + 2],
                    top = boxes[i * 4 + 3],
                    uri = r.uris[i]?.toString(),
                    destPageIndex = destPages[i],
                )
            if (i < r.annotCount) annotationLinks.add(link) else webLinks.add(link)
        }
        return buildPageLinks(pageIndex, size, annotationLinks, webLinks)
    }

    override suspend fun call(request: PdfRequest): Any? {
        val text =
            callWorker(
                docPtr,
                PdfRequest.json.encodeToString(PdfRequest.serializer(), request),
            ).awaitTyped<CallResult>().json
        return if (text == "null") null else PdfRequest.json.decodeFromString(request.resultSerializer(), text)
    }

    override suspend fun callBytes(request: PdfRequest): ByteArray? =
        callWorkerBytes(docPtr, PdfRequest.json.encodeToString(PdfRequest.serializer(), request))
            .awaitTyped<BytesResult>()
            .bytes
            ?.toByteArray()

    override fun close() {
        // Fire-and-forget; the worker closes the document and frees its bytes.
        closeDocument(docPtr)
    }

    private fun RenderQuality.toFlags(): Int =
        when (this) {
            RenderQuality.PREVIEW -> 0
            RenderQuality.FULL -> FPDF_ANNOT
        }

    private companion object {
        const val FPDF_ANNOT: Int = 0x01
        const val FPDF_REVERSE_BYTE_ORDER: Int = 0x10
    }
}

/**
 * Renders page [pageIndex] into a buffer the worker transferred (no copy on the way):
 * [widthPx] × [heightPx] pixels, B,G,R,A, no row padding. Null when the page cannot be
 * rendered.
 */
@InternalNucleusPdfApi
public suspend fun PdfDocument.renderPageBuffer(
    pageIndex: Int,
    widthPx: Int,
    heightPx: Int,
    quality: RenderQuality,
): ArrayBuffer? = (backend as WebPdfBackend).renderBuffer(pageIndex, widthPx, heightPx, quality)

/** Opens [bytes] as a PDF document; see the common declaration for the errors it throws. */
public actual suspend fun openPdfDocument(
    bytes: ByteArray,
    password: String?,
): PdfDocument {
    // A copy into a fresh JS ArrayBuffer on both targets (on jsMain too, though ByteArray IS
    // an Int8Array there): that buffer is transferred to the worker, which detaches it, and the
    // caller's bytes must survive (PdfReaderState reopens them with a password).
    val buffer = bytes.toJsArrayBuffer()
    val r =
        try {
            openDocument(buffer, password).awaitTyped<OpenResult>()
        } catch (e: CancellationException) {
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Throwable,
        ) {
            throw e.toOpenException()
        }
    return r.toDocument()
}

/** A new, empty document, in the worker. */
public actual suspend fun createPdfDocument(): PdfDocument = createDocument().awaitTyped<OpenResult>().toDocument()

private fun OpenResult.toDocument(): PdfDocument {
    val r = this
    return PdfDocument(
        backend = WebPdfBackend(r.doc),
        pageCount = r.pageCount,
        metadata =
            PdfMetadata(
                title = r.title,
                author = r.author,
                subject = r.subject,
                keywords = r.keywords,
                creator = r.creator,
                producer = r.producer,
            ),
    )
}

/**
 * Maps the worker's "(err=N)" rejection (FPDF_GetLastError) to the exceptions the native path
 * throws.
 */
private fun Throwable.toOpenException(): Throwable =
    when (
        val code =
            OPEN_ERROR
                .find(message.orEmpty())
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
    ) {
        null -> this
        else -> openError(code)
    }

private val OPEN_ERROR = Regex("""\(err=(\d+)\)""")
