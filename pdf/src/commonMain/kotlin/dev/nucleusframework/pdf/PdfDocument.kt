package dev.nucleusframework.pdf

/**
 * What a [PdfDocument] runs on: PDFium on its dispatcher (JVM, Android, iOS) or in the web
 * worker. Every operation answers like an empty page once the document is closed.
 */
internal interface PdfBackend {
    /** The document's id where PDFium runs (imports name their source by it). */
    val id: Int

    suspend fun pageSize(pageIndex: Int): PageSize

    suspend fun renderPage(
        pageIndex: Int,
        widthPx: Int,
        heightPx: Int,
        quality: RenderQuality,
    ): PdfBitmap?

    suspend fun pageText(pageIndex: Int): String

    suspend fun pageTextLayout(pageIndex: Int): PageTextLayout

    suspend fun pageLinks(pageIndex: Int): PageLinks

    /** [request]'s typed result (see [PdfRequest.resultSerializer]); null once the document is closed. */
    suspend fun call(request: PdfRequest): Any?

    /** The bytes [request] answers with, or null. */
    suspend fun callBytes(request: PdfRequest): ByteArray?

    fun close()
}

/**
 * A PDF document opened with PDFium by [openPdfDocument] (or made by [createPdfDocument]):
 * rendering, text, search, outline, links, annotations, interactive forms, page editing and
 * saving, with no UI (`pdf-compose` draws it).
 *
 * Every operation runs on PDFium's one thread in the process (a background dispatcher on JVM,
 * Android and iOS, a Web Worker on the web): call them from any coroutine. Rendering a page
 * that cannot be rendered, or any operation once the document is [close]d, answers like an
 * empty page (null, a zero size, no text, no links, false) instead of throwing: a close racing a
 * render is normal when a reader switches documents.
 *
 * Page and annotation indices are 0-based. Edits (pages inserted, deleted, moved or imported)
 * renumber pages, and removing an annotation renumbers the ones after it on its page.
 */
@Suppress("TooManyFunctions") // The document API: one function per PDFium capability.
public class PdfDocument internal constructor(
    internal val backend: PdfBackend,
    pageCount: Int,
    /** The document information dictionary, read when the document was opened. */
    public val metadata: PdfMetadata,
) : AutoCloseable {
    /** Number of pages; changes when pages are inserted, deleted or imported. */
    public var pageCount: Int = pageCount
        private set

    // ------------------------------------------------------------ pages and text

    /** The size of page [pageIndex] in points, rotation applied. */
    public suspend fun pageSize(pageIndex: Int): PageSize = backend.pageSize(pageIndex)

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
    ): PdfBitmap? = backend.renderPage(pageIndex, widthPx, heightPx, quality)

    /** The Unicode text of page [pageIndex]; empty when it has none. */
    public suspend fun pageText(pageIndex: Int): String = backend.pageText(pageIndex)

    /** The text of page [pageIndex] with its geometry, per line and per character. */
    public suspend fun pageTextLayout(pageIndex: Int): PageTextLayout = backend.pageTextLayout(pageIndex)

    /** The clickable links of page [pageIndex]: link annotations, then URLs detected in the text. */
    public suspend fun pageLinks(pageIndex: Int): PageLinks = backend.pageLinks(pageIndex)

    /** The label of page [pageIndex] (`iv`, `A-3`), or null when the document defines none. */
    public suspend fun pageLabel(pageIndex: Int): String? = query(PdfRequest.PageLabel(pageIndex), null)

    /** The rotation of page [pageIndex], in quarter turns clockwise (0..3). */
    public suspend fun pageRotation(pageIndex: Int): Int = query(PdfRequest.PageRotation(pageIndex), 0)

    // ------------------------------------------------------------ document

    /** Version, permissions, security, attachment and signature counts; null once closed. */
    public suspend fun info(): PdfDocumentInfo? = query(PdfRequest.Info, null)

    /** The outline (table of contents); empty when there is none. */
    public suspend fun outline(): List<PdfBookmark> = query(PdfRequest.Outline, emptyList())

    /**
     * Finds [query] in [pages], in reading order, up to [limit] matches. PDFium compares
     * case-insensitively unless [matchCase], and matches inside words unless [wholeWord].
     */
    public suspend fun search(
        query: String,
        matchCase: Boolean = false,
        wholeWord: Boolean = false,
        pages: IntRange = 0 until pageCount,
        limit: Int = DEFAULT_SEARCH_LIMIT,
    ): List<PdfSearchMatch> {
        if (query.isEmpty() || pages.isEmpty()) return emptyList()
        // In batches of pages: one request for a whole book held PDFium's thread for half a
        // second, and no page could render meanwhile.
        val matches = ArrayList<PdfSearchMatch>()
        var from = pages.first
        while (from <= pages.last && matches.size < limit) {
            val to = minOf(pages.last, from + SEARCH_BATCH_PAGES - 1)
            matches +=
                query(PdfRequest.Search(query, matchCase, wholeWord, from, to, limit - matches.size), emptyList())
            from = to + 1
        }
        return matches
    }

    /** The embedded files. */
    public suspend fun attachments(): List<PdfAttachment> = query(PdfRequest.Attachments, emptyList())

    /** The bytes of embedded file [index], or null. */
    public suspend fun attachmentBytes(index: Int): ByteArray? = backend.callBytes(PdfRequest.AttachmentBytes(index))

    /** The digital signatures, as written (PDFium does not verify them). */
    public suspend fun signatures(): List<PdfSignature> = query(PdfRequest.Signatures, emptyList())

    // ------------------------------------------------------------ annotations

    /** The annotations of page [pageIndex], form widgets included (with their field). */
    public suspend fun annotations(pageIndex: Int): List<PdfAnnotation> =
        query(PdfRequest.Annotations(pageIndex), emptyList())

    /** Adds an annotation to page [pageIndex]; its index, or -1 when PDFium refuses it. */
    public suspend fun addAnnotation(
        pageIndex: Int,
        spec: PdfAnnotationSpec,
    ): Int = query(PdfRequest.AddAnnotation(pageIndex, spec), -1)

    /**
     * Highlights (or underlines, strikes out, squiggles: [type]) the text of [match], one quad
     * per line. Its annotation index, or -1.
     */
    public suspend fun markText(
        match: PdfSearchMatch,
        type: PdfAnnotationType = PdfAnnotationType.HIGHLIGHT,
        color: PdfColor = PdfColor.HIGHLIGHT,
        contents: String? = null,
    ): Int {
        if (match.rects.isEmpty()) return -1
        val bounds =
            PdfRect(
                match.rects.minOf { it.left },
                match.rects.minOf { it.bottom },
                match.rects.maxOf { it.right },
                match.rects.maxOf { it.top },
            )
        return addAnnotation(
            match.pageIndex,
            PdfAnnotationSpec(
                type,
                bounds,
                color = color,
                contents = contents,
                quadPoints = match.rects.map(PdfQuad::of),
            ),
        )
    }

    /** Changes annotation [index] of page [pageIndex]. */
    public suspend fun updateAnnotation(
        pageIndex: Int,
        index: Int,
        update: PdfAnnotationUpdate,
    ): Boolean = query(PdfRequest.UpdateAnnotation(pageIndex, index, update), false)

    /** Removes annotation [index] of page [pageIndex]: the ones after it move down by one. */
    public suspend fun removeAnnotation(
        pageIndex: Int,
        index: Int,
    ): Boolean = query(PdfRequest.RemoveAnnotation(pageIndex, index), false)

    // ------------------------------------------------------------ forms

    /** Sets the text of the text field (or editable combo box) of widget [annotationIndex]. */
    public suspend fun setFormFieldText(
        pageIndex: Int,
        annotationIndex: Int,
        value: String,
    ): Boolean = query(PdfRequest.SetFormFieldText(pageIndex, annotationIndex, value), false)

    /** Checks or unchecks the check box or radio button of widget [annotationIndex]. */
    public suspend fun setFormFieldChecked(
        pageIndex: Int,
        annotationIndex: Int,
        checked: Boolean,
    ): Boolean = query(PdfRequest.SetFormFieldChecked(pageIndex, annotationIndex, checked), false)

    /** Selects (or deselects) [option] of the combo box or list box of widget [annotationIndex]. */
    public suspend fun selectFormFieldOption(
        pageIndex: Int,
        annotationIndex: Int,
        option: Int,
        selected: Boolean = true,
    ): Boolean = query(PdfRequest.SelectFormFieldOption(pageIndex, annotationIndex, option, selected), false)

    /**
     * Sends [event] to the interactive form of page [pageIndex], as a viewer does so a user can
     * fill fields in place; re-render [PdfFormEventResult.invalidatedPages] after it.
     */
    public suspend fun formEvent(
        pageIndex: Int,
        event: PdfFormEvent,
    ): PdfFormEventResult =
        query(
            PdfRequest.FormEvent(pageIndex, event),
            PdfFormEventResult(false, emptyList(), false, -1, null, null, emptyList(), -1, 0),
        )

    // ------------------------------------------------------------ page editing

    /** Sets the rotation of page [pageIndex] to [quarterTurns] clockwise. */
    public suspend fun rotatePage(
        pageIndex: Int,
        quarterTurns: Int,
    ): Boolean = edit(PdfRequest.RotatePage(pageIndex, quarterTurns))

    /** Deletes page [pageIndex]. */
    public suspend fun deletePage(pageIndex: Int): Boolean = edit(PdfRequest.DeletePage(pageIndex))

    /** Inserts a blank page of [width] × [height] points before page [at] (US Letter by default). */
    public suspend fun insertBlankPage(
        at: Int = pageCount,
        width: Float = LETTER_WIDTH,
        height: Float = LETTER_HEIGHT,
    ): Boolean = edit(PdfRequest.InsertBlankPage(at, width, height))

    /** Moves [pageIndices] (in this order) so the first lands at [destination]. */
    public suspend fun movePages(
        pageIndices: List<Int>,
        destination: Int,
    ): Boolean = edit(PdfRequest.MovePages(pageIndices, destination))

    /** Copies [pageIndices] of [source] (all of them when null) before page [at] of this document. */
    public suspend fun importPages(
        source: PdfDocument,
        pageIndices: List<Int>? = null,
        at: Int = pageCount,
    ): Boolean = edit(PdfRequest.ImportPages(source.backend.id, pageIndices, at))

    /** Merges the annotations and form fields of page [pageIndex] into its content. */
    public suspend fun flattenPage(
        pageIndex: Int,
        forPrint: Boolean = false,
    ): Boolean = edit(PdfRequest.FlattenPage(pageIndex, forPrint))

    /** Draws [text] on page [pageIndex] with its baseline origin at ([x], [y]) points. */
    public suspend fun addText(
        pageIndex: Int,
        text: String,
        x: Float,
        y: Float,
        fontSize: Float = DEFAULT_FONT_SIZE,
        font: PdfStandardFont = PdfStandardFont.HELVETICA,
        color: PdfColor = PdfColor(0, 0, 0),
    ): Boolean = edit(PdfRequest.AddText(pageIndex, text, x, y, fontSize, font, color))

    /** Draws [image] stretched over [rect] of page [pageIndex]. */
    public suspend fun addImage(
        pageIndex: Int,
        rect: PdfRect,
        image: PdfBitmap,
    ): Boolean = edit(PdfRequest.AddImage(pageIndex, rect, image.width, image.height, image.pixels))

    // ------------------------------------------------------------ save

    /** The document as a PDF file, edits and form values included; null when PDFium fails. */
    public suspend fun save(options: PdfSaveOptions = PdfSaveOptions()): ByteArray? =
        backend.callBytes(PdfRequest.Save(options))

    /** Frees the native document. Idempotent; operations still running answer like an empty page. */
    override fun close() {
        backend.close()
    }

    internal fun syncPageCount(count: Int) {
        pageCount = count
    }

    // The backend answers with the type PdfRequest.resultSerializer names for the request.
    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> query(
        request: PdfRequest,
        closed: T,
    ): T = (backend.call(request) ?: closed) as T

    private suspend fun edit(request: PdfRequest): Boolean {
        val edited = backend.call(request) as PdfRequest.Edited? ?: return false
        pageCount = edited.pageCount
        return edited.ok
    }

    private companion object {
        const val DEFAULT_SEARCH_LIMIT = 10_000
        const val LETTER_WIDTH = 612f
        const val LETTER_HEIGHT = 792f
        const val DEFAULT_FONT_SIZE = 12f
    }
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

/** A new, empty document, to fill with [PdfDocument.insertBlankPage], [PdfDocument.importPages], ... */
public expect suspend fun createPdfDocument(): PdfDocument

/** ~10-20 ms of a text-heavy book per request: renders get PDFium's thread in between. */
private const val SEARCH_BATCH_PAGES = 16
