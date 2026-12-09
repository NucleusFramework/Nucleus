// Offsets into PDFium's C structs and buffers, and loops that skip what PDFium cannot resolve.
@file:Suppress("MagicNumber", "LoopWithTooManyJumpStatements")

package dev.nucleusframework.pdf.internal

import dev.nucleusframework.pdf.PageLinks
import dev.nucleusframework.pdf.PageSize
import dev.nucleusframework.pdf.PageTextLayout
import dev.nucleusframework.pdf.PdfLink
import dev.nucleusframework.pdf.PdfMetadata
import dev.nucleusframework.pdf.buildPageLinks
import dev.nucleusframework.pdfium.FORM_OnAfterLoadPage
import dev.nucleusframework.pdfium.FORM_OnBeforeClosePage
import dev.nucleusframework.pdfium.FPDFAction_GetDest
import dev.nucleusframework.pdfium.FPDFAction_GetType
import dev.nucleusframework.pdfium.FPDFAction_GetURIPath
import dev.nucleusframework.pdfium.FPDFBitmap_BGRA
import dev.nucleusframework.pdfium.FPDFBitmap_CreateEx
import dev.nucleusframework.pdfium.FPDFBitmap_Destroy
import dev.nucleusframework.pdfium.FPDFBitmap_FillRect
import dev.nucleusframework.pdfium.FPDFDest_GetDestPageIndex
import dev.nucleusframework.pdfium.FPDFLink_CloseWebLinks
import dev.nucleusframework.pdfium.FPDFLink_CountRects
import dev.nucleusframework.pdfium.FPDFLink_CountWebLinks
import dev.nucleusframework.pdfium.FPDFLink_Enumerate
import dev.nucleusframework.pdfium.FPDFLink_GetAction
import dev.nucleusframework.pdfium.FPDFLink_GetAnnotRect
import dev.nucleusframework.pdfium.FPDFLink_GetDest
import dev.nucleusframework.pdfium.FPDFLink_GetRect
import dev.nucleusframework.pdfium.FPDFLink_GetURL
import dev.nucleusframework.pdfium.FPDFLink_LoadWebLinks
import dev.nucleusframework.pdfium.FPDFText_ClosePage
import dev.nucleusframework.pdfium.FPDFText_CountChars
import dev.nucleusframework.pdfium.FPDFText_CountRects
import dev.nucleusframework.pdfium.FPDFText_GetCharBox
import dev.nucleusframework.pdfium.FPDFText_GetCharOrigin
import dev.nucleusframework.pdfium.FPDFText_GetRect
import dev.nucleusframework.pdfium.FPDFText_GetText
import dev.nucleusframework.pdfium.FPDFText_GetUnicode
import dev.nucleusframework.pdfium.FPDFText_LoadPage
import dev.nucleusframework.pdfium.FPDF_ANNOT
import dev.nucleusframework.pdfium.FPDF_CloseDocument
import dev.nucleusframework.pdfium.FPDF_ClosePage
import dev.nucleusframework.pdfium.FPDF_CreateNewDocument
import dev.nucleusframework.pdfium.FPDF_ERR_FORMAT
import dev.nucleusframework.pdfium.FPDF_FFLDraw
import dev.nucleusframework.pdfium.FPDF_GetLastError
import dev.nucleusframework.pdfium.FPDF_GetMetaText
import dev.nucleusframework.pdfium.FPDF_GetPageCount
import dev.nucleusframework.pdfium.FPDF_GetPageHeightF
import dev.nucleusframework.pdfium.FPDF_GetPageSizeByIndexF
import dev.nucleusframework.pdfium.FPDF_GetPageWidthF
import dev.nucleusframework.pdfium.FPDF_InitLibrary
import dev.nucleusframework.pdfium.FPDF_LoadMemDocument64
import dev.nucleusframework.pdfium.FPDF_LoadPage
import dev.nucleusframework.pdfium.FPDF_REVERSE_BYTE_ORDER
import dev.nucleusframework.pdfium.FPDF_RenderPageBitmap
import dev.nucleusframework.pdfium.PDFACTION_GOTO
import dev.nucleusframework.pdfium.PDFACTION_UNSUPPORTED
import dev.nucleusframework.pdfium.PDFACTION_URI
import dev.nucleusframework.pdfium.PdfiumLibrary
import dev.nucleusframework.pdfium.PdfiumMemory
import dev.nucleusframework.pdfium.allocUtf8
import dev.nucleusframework.pdfium.readBytes
import dev.nucleusframework.pdfium.readUtf16
import dev.nucleusframework.pdfium.withAlloc

/** PDFium refused to open a document: [code] is `FPDF_GetLastError`'s (an `FPDF_ERR_*`). */
internal class PdfiumOpenException(
    val code: Int,
) : Exception("PDFium could not open the document (error $code)")

/**
 * One PDFium document, over the generated bindings of `:pdfium`: the logic every platform
 * shares, once (JVM, Android and iOS through `PdfDocument`, the web inside its worker).
 *
 * Synchronous and not thread-safe, like PDFium itself: every call, on every instance, must come
 * from the one thread (or dispatcher) that owns PDFium in the process. PDFium shares a FreeType
 * instance between documents, so one thread per document is not enough.
 *
 * Page indices out of range answer like a page that does not load: a zero size, no text, no
 * links, a failed render.
 */
internal class PdfiumEngine private constructor(
    doc: Long,
    private val bytes: Long,
) {
    /** `FPDF_DOCUMENT`; 0 once closed. */
    var doc: Long = doc
        private set

    /** This document's id in [byId], how requests name it (the web's worker, imports). */
    val id: Int = nextId++

    /** The form fill environment (`FPDF_FORMHANDLE`), with its callbacks' state. */
    internal val forms: PdfiumForms = PdfiumForms(this)

    val form: Long get() = forms.handle

    /** Changes when pages are inserted, deleted or imported. */
    var pageCount: Int = FPDF_GetPageCount(doc).coerceAtLeast(0)
        private set

    val metadata: PdfMetadata =
        PdfMetadata(
            title = metaText("Title"),
            author = metaText("Author"),
            subject = metaText("Subject"),
            keywords = metaText("Keywords"),
            creator = metaText("Creator"),
            producer = metaText("Producer"),
        )

    val isClosed: Boolean get() = doc == 0L

    /**
     * The last pages used, still loaded with their text page and links. A reader asks for a
     * page's layout, then its links, then renders it: building a text page is the expensive part
     * (seconds for a hostile page, measured by the fuzzer), so it is built once. Access order = LRU.
     */
    private val openPages = LinkedHashMap<Int, Page>()

    private fun start() {
        byId[id] = this
        forms.open()
    }

    internal class Page(
        val index: Int,
        val handle: Long,
    ) {
        /** Loaded on the first text call, closed with the page. */
        var text: Long = 0L
        var formLoaded: Boolean = false
        var links: Pair<List<PdfLink>, List<PdfLink>>? = null
    }

    /**
     * The size of page [pageIndex], read from the page tree without loading the page (a load
     * parses its content: as long as a render), unless it is loaded already.
     */
    fun pageSize(pageIndex: Int): PageSize {
        if (doc == 0L || pageIndex !in 0 until pageCount) return PageSize(0f, 0f)
        openPages[pageIndex]?.let { return sizeOf(it) }
        return PdfiumMemory.withAlloc(FS_SIZEF_BYTES) { size ->
            if (FPDF_GetPageSizeByIndexF(doc, pageIndex, size) == 0) {
                PageSize(0f, 0f)
            } else {
                PageSize(PdfiumMemory.getFloat(size), PdfiumMemory.getFloat(size + 4))
            }
        }
    }

    /**
     * Renders page [pageIndex] on a white background into [width] × [height] pixels at
     * [pixels], [stride] bytes per row, B,G,R,A (R,G,B,A when [rgba]). False when the page does
     * not load or the bitmap is refused.
     */
    fun render(
        pageIndex: Int,
        pixels: Long,
        width: Int,
        height: Int,
        stride: Int,
        annotations: Boolean,
        rgba: Boolean,
    ): Boolean {
        if (pixels == 0L || width <= 0 || height <= 0 || stride < width * BYTES_PER_PIXEL) return false
        val page = page(pageIndex) ?: return false
        val bitmap = FPDFBitmap_CreateEx(width, height, FPDFBitmap_BGRA, pixels, stride)
        if (bitmap == 0L) return false
        try {
            FPDFBitmap_FillRect(bitmap, 0, 0, width, height, WHITE)
            var flags = 0
            if (annotations) flags = flags or FPDF_ANNOT
            if (rgba) flags = flags or FPDF_REVERSE_BYTE_ORDER
            FPDF_RenderPageBitmap(bitmap, page.handle, 0, 0, width, height, 0, flags)
            // Widget appearances (fields, signatures) live in the form layer, drawn on top.
            if (annotations && form != 0L) {
                formPage(page)
                FPDF_FFLDraw(form, bitmap, page.handle, 0, 0, width, height, 0, flags)
            }
        } finally {
            FPDFBitmap_Destroy(bitmap)
        }
        return true
    }

    fun pageText(pageIndex: Int): String {
        val page = page(pageIndex) ?: return ""
        val text = textPage(page)
        if (text == 0L) return ""
        val count = FPDFText_CountChars(text)
        if (count <= 0) return ""
        // FPDFText_GetText takes [count] characters, then encodes them to UTF-16: a character
        // outside the BMP takes two units, so the result can be up to 2 * count units plus the
        // terminator. A (count + 1)-unit buffer, what its documentation suggests, overflows.
        val capacity = count * 2 + 1
        return PdfiumMemory.withAlloc(capacity * UTF16) { units ->
            // Returns the units written, terminator included.
            val written = FPDFText_GetText(text, 0, count, units)
            withoutTerminator(PdfiumMemory.readUtf16(units, minOf(written, capacity)))
        }
    }

    fun pageTextLayout(pageIndex: Int): PageTextLayout {
        val page = page(pageIndex) ?: return PageTextLayout.Empty
        val size = sizeOf(page)
        val text = textPage(page)
        if (text == 0L) return PageTextLayout(pageIndex, size, FloatArray(0), emptyArray(), IntArray(0), FloatArray(0))
        return PdfiumMemory.withAlloc(SCRATCH) { scratch ->
            val box = DoubleArray(4)
            val charCount = FPDFText_CountChars(text).coerceAtLeast(0)
            val codepoints = IntArray(charCount)
            val charBoxes = FloatArray(charCount * 4)
            val originY = FloatArray(charCount)
            for (index in 0 until charCount) {
                codepoints[index] = FPDFText_GetUnicode(text, index)
                // left, right, bottom, top
                if (FPDFText_GetCharBox(text, index, scratch, scratch + 8, scratch + 16, scratch + 24) != 0) {
                    readDoubles(scratch, box)
                    charBoxes[index * 4] = box[0].toFloat()
                    charBoxes[index * 4 + 1] = box[2].toFloat()
                    charBoxes[index * 4 + 2] = box[1].toFloat()
                    charBoxes[index * 4 + 3] = box[3].toFloat()
                }
                if (FPDFText_GetCharOrigin(text, index, scratch, scratch + 8) != 0) {
                    originY[index] = PdfiumMemory.getDouble(scratch + 8).toFloat()
                }
            }
            val rectCount = FPDFText_CountRects(text, 0, -1).coerceAtLeast(0)
            val rectBoxes = FloatArray(rectCount * 4)
            val rectText = PdfiumRectText(codepoints, charBoxes, originY)
            val rectTexts =
                Array(rectCount) { index ->
                    // left, top, right, bottom
                    if (FPDFText_GetRect(text, index, scratch, scratch + 8, scratch + 16, scratch + 24) == 0) {
                        return@Array ""
                    }
                    readDoubles(scratch, box)
                    rectBoxes[index * 4] = box[0].toFloat()
                    rectBoxes[index * 4 + 1] = box[3].toFloat()
                    rectBoxes[index * 4 + 2] = box[2].toFloat()
                    rectBoxes[index * 4 + 3] = box[1].toFloat()
                    rectText.text(
                        rectBoxes[index * 4],
                        rectBoxes[index * 4 + 1],
                        rectBoxes[index * 4 + 2],
                        rectBoxes[
                            index *
                                4 +
                                3,
                        ],
                    )
                }
            PageTextLayout(pageIndex, size, rectBoxes, rectTexts, codepoints, charBoxes)
        }
    }

    /** Link annotations, then the URLs and e-mail addresses PDFium detects in the text. */
    fun rawPageLinks(pageIndex: Int): Pair<List<PdfLink>, List<PdfLink>> {
        val page = page(pageIndex) ?: return emptyList<PdfLink>() to emptyList()
        page.links?.let { return it }
        val links =
            PdfiumMemory.withAlloc(SCRATCH) { scratch ->
                annotationLinks(page, scratch) to
                    webLinks(page, scratch)
            }
        page.links = links
        return links
    }

    fun pageLinks(pageIndex: Int): PageLinks {
        val page = page(pageIndex) ?: return PageLinks.Empty
        val (annotations, web) = rawPageLinks(pageIndex)
        return buildPageLinks(pageIndex, sizeOf(page), annotations, web)
    }

    /** Closes every page, then the document. Idempotent. */
    fun close() {
        if (doc == 0L) return
        openPages.values.forEach(::closePage)
        openPages.clear()
        // The form environment dereferences its document: it goes first.
        forms.close()
        FPDF_CloseDocument(doc)
        doc = 0L
        byId.remove(id)
        // PDFium read the bytes lazily for the document's whole life.
        if (bytes != 0L) PdfiumMemory.free(bytes)
        if (byId.isEmpty()) freePixelBuffer()
    }

    /** The loaded page whose handle is [handle], for the form callbacks. */
    internal fun openPageIndex(handle: Long): Int = openPages.values.firstOrNull { it.handle == handle }?.index ?: -1

    /** Makes sure the form layer knows [page] (needed before drawing or sending it events). */
    internal fun formPage(page: Page) {
        if (!page.formLoaded && form != 0L) {
            FORM_OnAfterLoadPage(page.handle, form)
            page.formLoaded = true
        }
    }

    /** Drops page [pageIndex] from the cache: the next use reloads it, its text and links. */
    internal fun invalidatePage(pageIndex: Int) {
        openPages.remove(pageIndex)?.let(::closePage)
    }

    /** After pages moved: every cached page is closed and the count read again. */
    internal fun pagesChanged() {
        openPages.values.forEach(::closePage)
        openPages.clear()
        pageCount = FPDF_GetPageCount(doc).coerceAtLeast(0)
    }

    internal fun page(pageIndex: Int): Page? {
        if (doc == 0L || pageIndex !in 0 until pageCount) return null
        openPages.remove(pageIndex)?.let { page ->
            openPages[pageIndex] = page // Most recently used last.
            return page
        }
        val handle = FPDF_LoadPage(doc, pageIndex)
        if (handle == 0L) return null
        val page = Page(pageIndex, handle)
        openPages[pageIndex] = page
        if (openPages.size > OPEN_PAGES) {
            val eldest = openPages.keys.first()
            openPages.remove(eldest)?.let(::closePage)
        }
        return page
    }

    private fun closePage(page: Page) {
        if (page.text != 0L) FPDFText_ClosePage(page.text)
        if (page.formLoaded) FORM_OnBeforeClosePage(page.handle, form)
        FPDF_ClosePage(page.handle)
    }

    /**
     * Runs [block] with the text page of page [pageIndex] (nothing when it does not load), for a
     * pass over many pages (search): a page already loaded is used as it is, any other is loaded
     * for [block] only, so the pass does not push the pages a reader shows out of [openPages].
     */
    internal inline fun withTextPage(
        pageIndex: Int,
        block: (text: Long) -> Unit,
    ) {
        if (doc == 0L || pageIndex !in 0 until pageCount) return
        openPages[pageIndex]?.let { page ->
            textPage(page).takeIf { it != 0L }?.let(block)
            return
        }
        val handle = FPDF_LoadPage(doc, pageIndex)
        if (handle == 0L) return
        try {
            val text = FPDFText_LoadPage(handle)
            if (text != 0L) {
                try {
                    block(text)
                } finally {
                    FPDFText_ClosePage(text)
                }
            }
        } finally {
            FPDF_ClosePage(handle)
        }
    }

    internal fun textPage(page: Page): Long {
        if (page.text == 0L) page.text = FPDFText_LoadPage(page.handle)
        return page.text
    }

    internal fun sizeOf(page: Page): PageSize =
        PageSize(FPDF_GetPageWidthF(page.handle), FPDF_GetPageHeightF(page.handle))

    internal fun metaText(tag: String): String? {
        val tagPointer = PdfiumMemory.allocUtf8(tag)
        try {
            val bytes = FPDF_GetMetaText(doc, tagPointer, 0L, 0L)
            if (bytes <= 2L || bytes > Int.MAX_VALUE) return null
            return PdfiumMemory.withAlloc(bytes.toInt()) { units ->
                FPDF_GetMetaText(doc, tagPointer, units, bytes)
                withoutTerminator(PdfiumMemory.readUtf16(units, bytes.toInt() / UTF16)).ifEmpty { null }
            }
        } finally {
            PdfiumMemory.free(tagPointer)
        }
    }

    private fun annotationLinks(
        page: Page,
        scratch: Long,
    ): List<PdfLink> {
        val links = ArrayList<PdfLink>()
        val position = scratch // int
        val linkOut = scratch + 8 // FPDF_LINK
        val rect = scratch + 16 // FS_RECTF: left, top, right, bottom
        PdfiumMemory.setInt(position, 0)
        while (FPDFLink_Enumerate(page.handle, position, linkOut) != 0) {
            val annotation = PdfiumMemory.getPointer(linkOut)
            if (annotation == 0L || FPDFLink_GetAnnotRect(annotation, rect) == 0) continue
            val action = FPDFLink_GetAction(annotation)
            val type = if (action != 0L) FPDFAction_GetType(action) else PDFACTION_UNSUPPORTED.toLong()
            var uri: String? = null
            var destPage = -1
            if (type == PDFACTION_URI.toLong()) {
                uri = uriPath(action)
            } else {
                var dest = FPDFLink_GetDest(doc, annotation)
                if (dest == 0L && type == PDFACTION_GOTO.toLong()) dest = FPDFAction_GetDest(doc, action)
                if (dest != 0L) destPage = FPDFDest_GetDestPageIndex(doc, dest)
                // A damaged document can point past its last page (seen by the fuzzer).
                if (destPage >= pageCount) destPage = -1
            }
            if (uri == null && destPage < 0) continue // nothing to act on
            links +=
                PdfLink(
                    left = PdfiumMemory.getFloat(rect),
                    bottom = PdfiumMemory.getFloat(rect + 12),
                    right = PdfiumMemory.getFloat(rect + 8),
                    top = PdfiumMemory.getFloat(rect + 4),
                    uri = uri,
                    destPageIndex = destPage,
                )
        }
        return links
    }

    /** A URI action's target: a NUL-terminated 7-bit ASCII byte string, per the PDF specification. */
    internal fun uriPath(action: Long): String? {
        val bytes = FPDFAction_GetURIPath(doc, action, 0L, 0L)
        if (bytes <= 1L || bytes > Int.MAX_VALUE) return null
        return PdfiumMemory.withAlloc(bytes.toInt()) { buffer ->
            FPDFAction_GetURIPath(doc, action, buffer, bytes)
            val ascii = PdfiumMemory.readBytes(buffer, bytes.toInt())
            val end = ascii.indexOf(0).let { if (it < 0) ascii.size else it }
            CharArray(end) { (ascii[it].toInt() and 0xFF).toChar() }.concatToString().ifEmpty { null }
        }
    }

    private fun webLinks(
        page: Page,
        scratch: Long,
    ): List<PdfLink> {
        val text = textPage(page)
        if (text == 0L) return emptyList()
        val webLinks = FPDFLink_LoadWebLinks(text)
        if (webLinks == 0L) return emptyList()
        val links = ArrayList<PdfLink>()
        val box = DoubleArray(4)
        try {
            for (index in 0 until FPDFLink_CountWebLinks(webLinks)) {
                val units = FPDFLink_GetURL(webLinks, index, 0L, 0)
                if (units <= 1) continue
                val url =
                    PdfiumMemory.withAlloc(units * UTF16) { buffer ->
                        // Returns the units written, terminator included.
                        val written = FPDFLink_GetURL(webLinks, index, buffer, units)
                        withoutTerminator(PdfiumMemory.readUtf16(buffer, minOf(written, units)))
                    }
                if (url.isEmpty()) continue
                // A URL wrapping across lines has one rect per line, each clickable.
                for (r in 0 until FPDFLink_CountRects(webLinks, index)) {
                    // left, top, right, bottom
                    if (FPDFLink_GetRect(webLinks, index, r, scratch, scratch + 8, scratch + 16, scratch + 24) ==
                        0
                    ) {
                        continue
                    }
                    readDoubles(scratch, box)
                    links +=
                        PdfLink(
                            left = box[0].toFloat(),
                            bottom = box[3].toFloat(),
                            right = box[2].toFloat(),
                            top = box[1].toFloat(),
                            uri = url,
                        )
                }
            }
        } finally {
            FPDFLink_CloseWebLinks(webLinks)
        }
        return links
    }

    internal companion object {
        private const val BYTES_PER_PIXEL = 4
        const val UTF16 = 2
        private const val OPEN_PAGES = 4

        /** Room for 4 doubles, or an int + a pointer + an FS_RECTF. */
        const val SCRATCH = 32

        /** `sizeof(FS_SIZEF)`: two floats. */
        private const val FS_SIZEF_BYTES = 8

        /** `FPDFBitmap_FillRect`'s color, 0xAARRGGBB: opaque white. */
        private const val WHITE = 0xFFFFFFFFL

        private var initialized = false

        /** [pixelBuffer]'s buffer and its size. */
        private var pixels = 0L
        private var pixelsSize = 0

        /**
         * Renders a [PdfBitmap][dev.nucleusframework.pdf.PdfBitmap] or the web's worker copies out
         * at once go through here: one buffer of at least [size] bytes, not zeroed, reused (PDFium
         * runs on one thread). A fresh 8.7 MB buffer per page cost 0.2 ms to map and as much to
         * zero (calloc; more in wasm, which zeroes by hand) before the fill overwrote it. Kept
         * up to [KEEP_PIXEL_BYTES] (see [releasePixelBuffer]), freed with the last document.
         * 0 when out of memory.
         */
        fun pixelBuffer(size: Int): Long {
            if (size > pixelsSize) {
                freePixelBuffer()
                pixels = PdfiumMemory.alloc(size)
                pixelsSize = if (pixels == 0L) 0 else size
            }
            return pixels
        }

        /** After a render through [pixelBuffer]: an unusually large buffer is not kept. */
        fun releasePixelBuffer() {
            if (pixelsSize > KEEP_PIXEL_BYTES) freePixelBuffer()
        }

        private fun freePixelBuffer() {
            PdfiumMemory.free(pixels)
            pixels = 0L
            pixelsSize = 0
        }

        /** 32 MiB: a 2 400 × 3 400 render, a page at 300 dpi or full screen on a 4K display. */
        private const val KEEP_PIXEL_BYTES = 32 shl 20
        private var nextId = 1

        /** The open documents, by [id]. */
        val byId: MutableMap<Int, PdfiumEngine> = HashMap()

        fun ensureInitialized() {
            if (initialized) return
            PdfiumLibrary.ensureLoaded()
            FPDF_InitLibrary()
            initialized = true
        }

        /** A new, empty document (`FPDF_CreateNewDocument`). */
        fun create(): PdfiumEngine {
            ensureInitialized()
            val doc = FPDF_CreateNewDocument()
            check(doc != 0L) { "PDFium could not create a document" }
            return PdfiumEngine(doc, 0L).also { it.start() }
        }

        /**
         * Opens [data] (copied: the caller keeps its array) with [password]. Throws
         * [PdfiumOpenException] when PDFium refuses it.
         */
        fun open(
            data: ByteArray,
            password: String?,
        ): PdfiumEngine {
            ensureInitialized()
            if (data.isEmpty()) throw PdfiumOpenException(FPDF_ERR_FORMAT)
            val bytes = PdfiumMemory.alloc(data.size)
            check(bytes != 0L) { "Out of native memory (${data.size} bytes)" }
            PdfiumMemory.write(bytes, data)
            val passwordPointer = PdfiumMemory.allocUtf8(password)
            val doc =
                try {
                    FPDF_LoadMemDocument64(bytes, data.size.toLong(), passwordPointer)
                } finally {
                    PdfiumMemory.free(passwordPointer)
                }
            if (doc == 0L) {
                val code = FPDF_GetLastError().toInt()
                PdfiumMemory.free(bytes)
                throw PdfiumOpenException(code)
            }
            return PdfiumEngine(doc, bytes).also { it.start() }
        }

        /**
         * Drops the terminating NUL of a PDFium UTF-16 result, and only that: a NUL inside the
         * text, or right before the terminator, is a real character (a <00> glyph), and dropping
         * it would shift every index after it.
         */
        fun withoutTerminator(text: String): String = if (text.endsWith('\u0000')) text.dropLast(1) else text

        /**
         * [unicode] as PDFium's FX_UTF16Encode writes it: a pair above the BMP, else its low
         * 16 bits; nothing for 0.
         */
        fun appendUtf16(
            out: StringBuilder,
            unicode: Int,
        ) {
            if (unicode == 0) return
            if (unicode in 0x10000..0x10FFFF) {
                val v = unicode - 0x10000
                out.append((0xD800 + (v ushr 10)).toChar())
                out.append((0xDC00 + (v and 0x3FF)).toChar())
            } else {
                out.append((unicode and 0xFFFF).toChar())
            }
        }

        /**
         * Reads [into].size doubles at [pointer], with no allocation: a typed read each (a JNI
         * call on JVM and Android, a load on iOS, a cached DataView on the web, where a byte
         * copy made a typed array per character of a text layout).
         */
        fun readDoubles(
            pointer: Long,
            into: DoubleArray,
        ) {
            for (i in into.indices) into[i] = PdfiumMemory.getDouble(pointer + i * Double.SIZE_BYTES)
        }
    }
}
