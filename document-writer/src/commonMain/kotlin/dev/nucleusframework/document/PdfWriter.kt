@file:Suppress("MagicNumber") // Buffer sizes, PDF type numbers

package dev.nucleusframework.document

import dev.nucleusframework.document.internal.Bytes
import dev.nucleusframework.document.internal.Catalog
import dev.nucleusframework.document.internal.ImageData
import dev.nucleusframework.document.internal.Images
import dev.nucleusframework.document.internal.PdfFile
import dev.nucleusframework.document.internal.crypto.StandardSecurity
import dev.nucleusframework.document.internal.font.FontFile
import dev.nucleusframework.document.internal.wellFormed

/** Makes a PDF in memory: [build] adds its fonts and pages. */
public fun buildPdf(
    options: PdfWriterOptions = PdfWriterOptions(),
    build: PdfWriter.() -> Unit,
): ByteArray {
    val out = Bytes(1 shl 14)
    val writer = PdfWriter({ bytes, offset, length -> out.bytes(bytes, offset, offset + length) }, options)
    writer.build()
    writer.finish()
    return out.toByteArray()
}

/**
 * Writes a new PDF to [output], page after page: each one leaves memory as it ends, so a book of
 * thousands of pages takes little more than its fonts. In pure Kotlin, on every platform.
 *
 * ```
 * val writer = PdfWriter(DocumentOutput(stream::write))
 * val font = writer.font(ttf)
 * writer.page(PageSize.A4) { text(font, 12f, 72f, 720f, "Hello") }
 * writer.finish()
 * ```
 *
 * It neither reads nor renders a PDF.
 *
 * The same calls write the same bytes (in JavaScript, whose floats are longer, coordinates may differ
 * from other platforms by their last digit). Not thread-safe: one thread at a time. If a page's block
 * throws, the page is left out and the writer goes on; if [output] throws, the file is lost and
 * every later call fails.
 */
@Suppress("TooManyFunctions") // The document API: one function per thing a PDF holds.
@OptIn(InternalNucleusDocumentApi::class)
public class PdfWriter internal constructor(
    output: DocumentOutput,
    internal val options: PdfWriterOptions,
    private val sheets: PageSheets?,
) : DocumentWriter<PdfCanvas> {
    public constructor(
        output: DocumentOutput,
        options: PdfWriterOptions = PdfWriterOptions(),
    ) : this(output, options, null)

    private var isFinished = false
    private var isBroken = false
    private var isDrawing = false

    private val file =
        PdfFile(
            { bytes, offset, length ->
                // Bytes may be missing from now on, whatever the caller does with the exception
                isBroken = true
                output.write(bytes, offset, length)
                isBroken = false
            },
            options.encryption?.let { StandardSecurity(it) },
            options.signature?.signer,
        )
    private val catalog = Catalog(file, options)
    private val fonts = ArrayList<PdfFont>()
    private val pages = ArrayList<PageContent>()
    private val tiles = HashMap<Pair<PagePaint.Tile, List<Float>>, Int>()
    private val states = HashMap<Triple<Float, Float, PdfBlendMode>, Int>()

    override val pageCount: Int get() = pages.size

    /** What the document says of itself; may be set until [finish]. */
    public var metadata: PdfDocumentMetadata = PdfDocumentMetadata()

    /** How a reader should first show the document; may be set until [finish]. */
    public var viewing: PdfViewing = PdfViewing()

    internal fun checkOpen() {
        check(!isBroken) { "The output failed: the file is incomplete" }
        check(!isFinished) { "The document is finished" }
    }

    internal val needsUnicode: Boolean get() = options.universalAccessibility || options.conformance?.level == "U"

    internal fun reserve(): Int = file.newId()

    // ------------------------------------------------------------ fonts and images

    override fun font(
        bytes: ByteArray,
        collectionIndex: Int,
    ): DocumentFont {
        checkOpen()
        require(collectionIndex >= 0) { "collectionIndex cannot be negative, was $collectionIndex" }
        val parsed = FontFile(bytes, collectionIndex)
        if (parsed.embeddingForbidden) {
            throw DocumentFontException(
                "${parsed.postScriptName}'s license forbids embedding (fsType)",
            )
        }
        return PdfFont(this, file.newId(), parsed).also { fonts += it }
    }

    override fun jpeg(bytes: ByteArray): DocumentImage = image(Images.jpeg(bytes))

    override fun png(bytes: ByteArray): DocumentImage = image(Images.png(bytes))

    override fun image(
        width: Int,
        height: Int,
        rgba: ByteArray,
    ): DocumentImage = image(Images.rgba(width, height, rgba))

    private fun image(data: ImageData): DocumentImage {
        checkOpen()
        if (data.channels == CMYK) checkConformance { "PDF/A does not allow CMYK images here: its output is sRGB" }
        val mask =
            data.alpha?.let { alpha ->
                file.newId().also { id ->
                    file.stream(id, alpha) { imageHead(data.width, data.height, 1) }
                }
            }
        val id = file.newId()
        file.stream(id, data.samples, filter = if (data.jpeg) "DCTDecode" else null) {
            imageHead(data.width, data.height, data.channels)
            if (data.inverted) ascii("/Decode[1 0 1 0 1 0 1 0]")
            if (mask != null) ascii("/SMask ").ref(mask)
        }
        return PdfImage(this, id, data.width, data.height, mask != null)
    }

    private fun Bytes.imageHead(
        width: Int,
        height: Int,
        channels: Int,
    ) {
        ascii("/Type/XObject/Subtype/Image/Width ").int(width).ascii("/Height ").int(height)
        ascii("/BitsPerComponent 8/ColorSpace/").ascii(colorSpace(channels))
    }

    /**
     * A paint that repeats [draw] every [width] by [height] points, from the origin of the canvas
     * it is used on. Make it before the page.
     */
    public fun tile(
        width: Float,
        height: Float,
        draw: PdfCanvas.() -> Unit,
    ): PagePaint {
        checkOpen()
        check(!isDrawing) { "A tile is made before the page that uses it" }
        require(width in MIN_TILE..MAX_TILE && height in MIN_TILE..MAX_TILE) {
            "A tile's sides must be between $MIN_TILE and $MAX_TILE points, were $width × $height"
        }
        val content = PageContent(0).apply { isDetached = true }
        val canvas = PdfCanvas(this, content, width, height, PageMatrix.Identity, inGroup = true)
        canvas.withoutTags()
        isDrawing = true
        try {
            canvas.run(draw)
        } finally {
            isDrawing = false
        }
        checkOpen()
        writeForms(content)
        return PagePaint.Tile(this, content.usesTransparency, width, height, canvas.out, canvas.resources)
    }

    override fun drawing(
        width: Float,
        height: Float,
        draw: PdfCanvas.() -> Unit,
    ): DocumentDrawing {
        checkOpen()
        check(!isDrawing) { "A drawing is made before the page that uses it" }
        require(width > 0f && height > 0f) { "A drawing needs a size, was $width × $height" }
        val content = PageContent(0).apply { isDetached = true }
        val canvas = PdfCanvas(this, content, width, height, PageMatrix.Identity, inGroup = true)
        canvas.withoutTags()
        isDrawing = true
        try {
            canvas.run(draw)
        } finally {
            isDrawing = false
        }
        checkOpen()
        writeForms(content)
        val form = PageContent.Form(reserve(), PageRectangle(0f, 0f, width, height), canvas.out, canvas.resources)
        writeForm(file, form, isGroup = false)
        return PdfDrawing(this, form.id, content.usesTransparency)
    }

    // ------------------------------------------------------------ pages

    override fun page(
        size: PageSize,
        rotation: Int,
        trim: PageRectangle?,
        bleed: PageRectangle?,
        isFront: Boolean,
        draw: PdfCanvas.() -> Unit,
    ): Int {
        checkOpen()
        check(!isDrawing) { "A page cannot be added while another is drawn" }
        checkPage(size, rotation, trim, bleed)
        check(pages.size < MAX_PAGES) { "A document cannot have over $MAX_PAGES pages" }
        val content = PageContent(catalog.pageId(pages.size))
        val (turned, turn) = size.turned(rotation)
        val place = sheets?.place(turned)
        val sheet = place?.sheet ?: size
        val canvas = PdfCanvas(this, content, size.width, size.height, PageMatrix.Identity, inGroup = false, sheet)
        isDrawing = true
        try {
            canvas.run {
                if (place != null) {
                    transform(turn.then(place.matrix))
                    // What a page draws past its edges is not seen: on a larger sheet it would be
                    clip(PagePath.rectangle(PageRectangle(0f, 0f, size.width, size.height)))
                }
                draw()
            }
        } finally {
            isDrawing = false
        }
        // A font, an image or an output failing inside the block is told here if it was swallowed
        checkOpen()
        write(content, canvas, sheet, isFront) {
            if (place != null) return@write
            val degrees = (rotation % FULL_TURN + FULL_TURN) % FULL_TURN
            if (degrees != 0) ascii("/Rotate ").int(degrees)
            box("/BleedBox", bleed)
            box("/TrimBox", trim)
        }
        content.committed = true
        pages += content
        return pages.lastIndex
    }

    private fun write(
        page: PageContent,
        canvas: PdfCanvas,
        size: PageSize,
        isFront: Boolean,
        entries: Bytes.() -> Unit,
    ) {
        writeForms(page)
        val content = file.newId()
        file.stream(content, canvas.out.data, canvas.out.size)
        catalog.links(page)
        catalog.widgets(page)
        file.put(page.id) {
            ascii("<</Type/Page/Parent ").ref(catalog.place(pages.size, isFront))
            ascii("/MediaBox[").box(size).ascii("]")
            entries()
            canvas.resources.write(this)
            ascii("/Contents ").ref(content)
            if (page.usesTransparency) ascii("/Group<</S/Transparency/CS/DeviceRGB>>")
            val signature = catalog.signatureField(pages.size)
            if (page.links.isNotEmpty() || page.widgets.isNotEmpty() || signature != 0) {
                ascii("/Annots[")
                for (link in page.links) ref(link.ref.annotation).space()
                for (widget in page.widgets) ref(widget.id).space()
                if (signature != 0) ref(signature)
                ascii("]")
                if (options.tagged) ascii("/Tabs/S")
            }
            catalog.structureParents(page, this)
            ascii(">>")
        }
    }

    private fun Bytes.box(
        name: String,
        box: PageRectangle?,
    ) {
        if (box == null) return
        ascii(name)
            .ascii("[")
            .number(box.left)
            .space()
            .number(box.bottom)
            .space()
        number(box.right).space().number(box.top).ascii("]")
    }

    private fun Bytes.box(size: PageSize): Bytes = ascii("0 0 ").number(size.width).space().number(size.height)

    // ------------------------------------------------------------ navigation

    /** Adds entries to the outline, the table of contents a reader shows beside the pages. */
    public fun outline(build: PdfOutlineScope.() -> Unit) {
        checkOpen()
        catalog.outline += PdfOutlineScope(0).apply(build).entries
    }

    /** Names a place, for [PdfTarget.named] here and for addresses ending in `#name`. */
    public fun destination(
        name: String,
        target: PdfTarget,
    ) {
        checkOpen()
        require(target is PdfTarget.Page) { "A name stands for a page of the document" }
        val key = name.wellFormed()
        require(key.isNotEmpty() && key !in catalog.destinations) { "The name '$name' is empty or already used" }
        catalog.destinations[key] = target
    }

    /**
     * From page [fromPage] of the document on, readers show [prefix] and a number starting at [firstNumber] in
     * [style].
     */
    public fun pageLabels(
        fromPage: Int,
        style: PdfLabelStyle?,
        prefix: String = "",
        firstNumber: Int = 1,
    ) {
        checkOpen()
        require(fromPage >= 0) { "A page index cannot be negative, was $fromPage" }
        require(firstNumber >= 1) { "Numbers start at 1, was $firstNumber" }
        catalog.labels[fromPage] = Catalog.Label(style, prefix.wellFormed(), firstNumber)
    }

    // ------------------------------------------------------------ structure and files

    /**
     * Describes the document to screen readers: adds elements, in reading order, holding what
     * [PdfCanvas.content] marked. Needs [PdfWriterOptions.tagged].
     */
    public fun structure(build: PdfStructureScope.() -> Unit) {
        checkOpen()
        check(options.tagged) { "A structure needs PdfWriterOptions(tagged = true)" }
        PdfStructureScope(this, catalog.structure, 0).build()
    }

    /** Attaches a file, listed by readers under [name]. [mimeType] is like `text/csv`. */
    public fun attach(
        name: String,
        bytes: ByteArray,
        mimeType: String = "application/octet-stream",
        description: String? = null,
        modified: PdfDate? = null,
    ) {
        checkOpen()
        val key = name.wellFormed()
        require(
            key.isNotBlank() &&
                catalog.attachments.none {
                    it.first == key
                },
        ) { "The name '$name' is empty or already used" }
        require(MIME.matches(mimeType)) { "Not a MIME type: $mimeType" }
        if (options.conformance?.part ==
            2
        ) {
            throw PdfConformanceException("PDF/A-2 does not allow attached files: use PDF/A-3")
        }
        if (options.conformance != null &&
            modified == null
        ) {
            throw PdfConformanceException("PDF/A-3 needs the date of attached files")
        }
        catalog.attach(key, bytes, mimeType, description?.wellFormed(), modified)
    }

    // ------------------------------------------------------------ end

    /**
     * Writes what is left: fonts, outline, structure, index. The document must have a page, and
     * every link must lead somewhere; otherwise this throws and what is missing can be added.
     */
    override fun finish() {
        checkOpen()
        check(!isDrawing) { "The document cannot finish while a page is drawn" }
        check(pages.isNotEmpty()) { "A document needs at least one page" }
        catalog.check(pages, metadata)
        val order = sheets.order(pages.size)
        check(order.isNotEmpty()) { "None of the document's pages is kept" }
        isFinished = true
        for (font in fonts) if (font.isUsed) font.write(file)
        catalog.finish(order, metadata, viewing)
    }

    // ------------------------------------------------------------ shared by canvases

    internal fun graphicsState(
        fill: Float,
        stroke: Float,
        blend: PdfBlendMode,
    ): Int =
        states.getOrPut(Triple(fill, stroke, blend)) {
            file.put {
                ascii("<</Type/ExtGState/ca ").number(fill).ascii("/CA ").number(stroke)
                ascii("/BM/").ascii(blend.pdfName).ascii(">>")
            }
        }

    /** What [content] kept apart, written now that it is part of the document. */
    private fun writeForms(content: PageContent) {
        for (form in content.forms) writeForm(file, form)
        for ((state, mask) in content.masks) {
            file.put(state) { ascii("<</Type/ExtGState/SMask<</Type/Mask/S/Luminosity/G ").ref(mask).ascii(">>>>") }
        }
    }

    /** [tile] placed by [matrix]: the same place gives the same object. */
    internal fun pattern(
        tile: PagePaint.Tile,
        matrix: PageMatrix,
    ): Int {
        val place = with(matrix) { listOf(a, b, c, d, e, f) }
        return tiles.getOrPut(tile to place) { file.newId().also { writeTile(it, tile, place) } }
    }

    private fun writeTile(
        id: Int,
        tile: PagePaint.Tile,
        place: List<Float>,
    ) {
        file.stream(id, tile.content.data, tile.content.size) {
            ascii("/Type/Pattern/PatternType 1/PaintType 1/TilingType 1/BBox[0 0 ")
            number(tile.width)
                .space()
                .number(tile.height)
                .ascii("]/XStep ")
                .number(tile.width)
            ascii("/YStep ").number(tile.height).ascii("/Matrix[")
            for (v in place) number(v).space()
            ascii("]")
            tile.resources.write(this)
        }
    }

    internal fun checkField(
        field: PdfField,
        others: List<Widget>,
    ) {
        catalog.checkField(field, others)
    }

    internal fun gradient(
        gradient: PagePaint.Gradient,
        matrix: PageMatrix,
    ): Int =
        file.put {
            ascii("<</Type/Pattern/PatternType 2/Matrix[")
            with(matrix) { for (v in listOf(a, b, c, d, e, f)) number(v).space() }
            ascii("]/Shading<</ShadingType ").int(if (gradient.radial) 3 else 2)
            ascii("/ColorSpace/")
                .ascii(
                    colorSpace(
                        gradient.stops
                            .first()
                            .color.components.size,
                    ),
                ).ascii("/Coords[")
            for (c in gradient.coordinates) number(c).space()
            ascii("]/Extend[").ascii(if (gradient.extend) "true true" else "false false").ascii("]/Function ")
            function(gradient.stops)
            ascii(">>>>")
        }

    /** Straight changes from stop to stop, stitched together. */
    private fun Bytes.function(stops: List<PageGradientStop>) {
        // Stops at the same thousandth would make empty intervals, which readers divide by
        val kept = ArrayList<Pair<Int, PageGradientStop>>()
        for (stop in stops) kept += (stop.offset * STOP_STEPS + 0.5f).toInt() to stop
        if (kept.first().first > 0) kept.add(0, 0 to stops.first())
        if (kept.last().first < STOP_STEPS) kept += STOP_STEPS to stops.last()
        val parts = kept.zipWithNext().filter { (from, to) -> to.first > from.first }

        ascii("<</FunctionType 3/Domain[0 1]/Functions[")
        for ((from, to) in parts) {
            ascii("<</FunctionType 2/Domain[0 1]/N 1/C0[")
            from.second.color.operands(this)
            ascii("]/C1[")
            to.second.color.operands(this)
            ascii("]>>")
        }
        ascii("]/Bounds[")
        for ((from, _) in parts.drop(1)) number(from.first / STOP_STEPS.toDouble()).space()
        ascii("]/Encode[")
        repeat(parts.size) { ascii("0 1 ") }
        ascii("]>>")
    }

    internal fun checkPaint(paint: PagePaint) {
        val color =
            when (paint) {
                is PagePaint.Color -> paint
                is PagePaint.Gradient -> paint.stops.first().color
                is PagePaint.Tile -> {
                    require(paint.owner === this) { "The tile belongs to another document" }
                    return // Its colors were checked as it was drawn
                }
            }
        if (color.components.size != CMYK || options.conformance == null) return
        checkConformance { "PDF/A does not allow CMYK colors here: its output is sRGB" }
    }

    internal fun checkMissingGlyph(
        font: PdfFont,
        text: String,
    ) = checkConformance { "PDF/A and PDF/UA do not allow missing glyphs: $font has none for '$text'" }

    private inline fun checkConformance(message: () -> String) {
        if (options.conformance != null || options.universalAccessibility) throw PdfConformanceException(message())
    }

    private companion object {
        const val CMYK = 4
        const val FULL_TURN = 360
        const val MIN_TILE = 1f
        const val MAX_TILE = 14_400f
        const val STOP_STEPS = 1000
        const val MAX_PAGES = 1_000_000
        val MIME = Regex("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+")

        fun colorSpace(channels: Int): String =
            when (channels) {
                1 -> "DeviceGray"
                CMYK -> "DeviceCMYK"
                else -> "DeviceRGB"
            }
    }
}
