package dev.nucleusframework.pdf

/**
 * A PDF document opened with PDFium by [openPdfDocument]: page sizes, rendering, text, text
 * geometry and links, with no UI (`pdf-compose` draws it).
 *
 * Every operation runs on PDFium's one thread in the process (a background dispatcher on JVM,
 * Android and iOS, a Web Worker on the web): call them from any coroutine. Rendering a page
 * that cannot be rendered, or any operation once the document is [close]d, answers like an
 * empty page (null, a zero size, no text, no links) instead of throwing: a close racing a render
 * is normal when a reader switches documents.
 */
public expect class PdfDocument : AutoCloseable {
    /** Number of pages. */
    public val pageCount: Int

    /** The document information dictionary, read when the document was opened. */
    public val metadata: PdfMetadata

    /** The size of page [pageIndex] (0-based) in points, rotation applied. */
    public suspend fun pageSize(pageIndex: Int): PageSize

    /**
     * Renders page [pageIndex] into [widthPx] × [heightPx] pixels (a copy, R,G,B,A), with
     * annotations and form widgets when [quality] is [RenderQuality.FULL]. Null when the page
     * cannot be rendered: the document was closed, the page does not load, or the bitmap
     * cannot be allocated.
     */
    public suspend fun renderPage(
        pageIndex: Int,
        widthPx: Int,
        heightPx: Int,
        quality: RenderQuality = RenderQuality.FULL,
    ): PdfBitmap?

    /** The Unicode text of page [pageIndex]; empty when it has none. */
    public suspend fun pageText(pageIndex: Int): String

    /** The text of page [pageIndex] with its geometry, per line and per character. */
    public suspend fun pageTextLayout(pageIndex: Int): PageTextLayout

    /** The clickable links of page [pageIndex]: link annotations, then URLs detected in the text. */
    public suspend fun pageLinks(pageIndex: Int): PageLinks

    /** Frees the native document. Idempotent; operations still running answer like an empty page. */
    override fun close()
}

/**
 * Opens a PDF from [bytes] (copied: the array stays the caller's) with [password], if it is
 * encrypted. Throws [PdfPasswordException] when the password is missing or wrong,
 * [PdfFormatException] when the bytes are not a readable PDF, and [IllegalStateException] when
 * PDFium refuses it for another reason (an unsupported security handler).
 */
public expect suspend fun openPdfDocument(
    bytes: ByteArray,
    password: String? = null,
): PdfDocument
