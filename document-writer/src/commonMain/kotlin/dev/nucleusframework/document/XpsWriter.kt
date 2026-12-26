@file:Suppress("MagicNumber") // Buffer sizes, where a GUID has its dashes

package dev.nucleusframework.document

import dev.nucleusframework.document.internal.Bytes
import dev.nucleusframework.document.internal.ImageData
import dev.nucleusframework.document.internal.Images
import dev.nucleusframework.document.internal.Zip
import dev.nucleusframework.document.internal.font.FontFile

/** Makes an XPS document in memory: [build] adds its fonts and pages. */
public fun buildXps(build: DocumentWriter<PageCanvas>.() -> Unit): ByteArray {
    val out = Bytes(1 shl 14)
    val writer = XpsWriter { bytes, offset, length -> out.bytes(bytes, offset, offset + length) }
    writer.build()
    writer.finish()
    return out.toByteArray()
}

/**
 * Writes a new XPS document (the format of the Windows print path) to [output], page after page:
 * each one leaves memory as it ends. In pure Kotlin, on every platform.
 *
 * It holds what a [PageCanvas] draws, to be printed: its texts are glyphs, which readers neither find nor copy. For a
 * document to read or to keep, write a PDF. A JPEG with four inks is refused, and CMYK colors are written as RGB.
 *
 * Not thread-safe: one thread at a time. If a page's block throws, the page is left out and the writer goes on; if
 * [output] throws, the file is lost and every later call fails.
 */
@OptIn(InternalNucleusDocumentApi::class)
public class XpsWriter internal constructor(
    output: DocumentOutput,
    private val sheets: PageSheets?,
) : DocumentWriter<PageCanvas> {
    public constructor(output: DocumentOutput) : this(output, null)

    private class Page(
        val part: Int,
        val sheet: PageSize,
    )

    private var isFinished = false
    private var isBroken = false
    private var isDrawing = false

    private val zip =
        Zip { bytes, offset, length ->
            // Bytes may be missing from now on, whatever the caller does with the exception
            isBroken = true
            output.write(bytes, offset, length)
            isBroken = false
        }
    private val fonts = ArrayList<XpsFont>()
    private var imageCount = 0
    private val front = ArrayList<Page>()
    private val body = ArrayList<Page>()

    override val pageCount: Int get() = front.size + body.size

    private fun checkOpen() {
        check(!isBroken) { "The output failed: the file is incomplete" }
        check(!isFinished) { "The document is finished" }
    }

    // ------------------------------------------------------------ fonts and images

    override fun font(
        bytes: ByteArray,
        collectionIndex: Int,
    ): DocumentFont {
        checkOpen()
        require(collectionIndex >= 0) { "collectionIndex cannot be negative, was $collectionIndex" }
        val file = FontFile(bytes, collectionIndex)
        if (file.embeddingForbidden) {
            throw DocumentFontException("${file.postScriptName}'s license forbids embedding (fsType)")
        }
        file.checkStandsAlone()
        return XpsFont(this, fonts.size, file).also { fonts += it }
    }

    override fun jpeg(bytes: ByteArray): DocumentImage {
        checkOpen()
        val data = Images.jpeg(bytes)
        if (data.channels == CMYK) throw DocumentImageException("An XPS document cannot show a CMYK JPEG here")
        return image(data, "jpg", Images.jpegAt96Dpi(bytes))
    }

    override fun png(bytes: ByteArray): DocumentImage = image(Images.png(bytes))

    override fun image(
        width: Int,
        height: Int,
        rgba: ByteArray,
    ): DocumentImage = image(Images.rgba(width, height, rgba))

    // Written again rather than as it came: a brush takes an image by its size in inches, which PNGs may tell
    private fun image(data: ImageData): DocumentImage {
        checkOpen()
        return image(data, "png", Images.toPng(data))
    }

    private fun image(
        data: ImageData,
        extension: String,
        file: ByteArray,
    ): DocumentImage {
        val image = XpsImage(this, "/Resources/Images/${++imageCount}.$extension", data.width, data.height)
        zip.stored(image.uri, file)
        return image
    }

    // ------------------------------------------------------------ pages

    override fun drawing(
        width: Float,
        height: Float,
        draw: PageCanvas.() -> Unit,
    ): DocumentDrawing {
        checkOpen()
        check(!isDrawing) { "A drawing is made before the page that uses it" }
        require(width > 0f && height > 0f) { "A drawing needs a size, was $width × $height" }
        val canvas = XpsCanvas(this, width, height, upsideDown(height))
        draw(canvas, draw)
        checkOpen()
        return XpsDrawing(this, width, height, canvas.out, canvas.resources)
    }

    private fun draw(
        canvas: XpsCanvas,
        block: PageCanvas.() -> Unit,
    ) {
        isDrawing = true
        try {
            canvas.run(block)
        } finally {
            isDrawing = false
        }
    }

    override fun page(
        size: PageSize,
        rotation: Int,
        trim: PageRectangle?,
        bleed: PageRectangle?,
        isFront: Boolean,
        draw: PageCanvas.() -> Unit,
    ): Int {
        checkOpen()
        check(!isDrawing) { "A page cannot be added while another is drawn" }
        checkPage(size, rotation, trim, bleed)
        val (turned, turn) = size.turned(rotation)
        val place = sheets?.place(turned)
        val sheet = place?.sheet ?: turned
        val matrix = if (place == null) turn else turn.then(place.matrix)
        val canvas = XpsCanvas(this, size.width, size.height, matrix.then(upsideDown(sheet.height)))
        // What a page draws past its edges is not seen: on a larger sheet it would be
        val whole = PagePath.rectangle(PageRectangle(0f, 0f, size.width, size.height))
        draw(canvas) {
            if (place != null) clip(whole)
            draw()
        }
        // A font, an image or an output failing inside the block is told here if it was swallowed
        checkOpen()
        val part = pageCount + 1
        write(part, sheet, canvas)
        (if (isFront) front else body) += Page(part, sheet)
        return part - 1
    }

    private fun write(
        part: Int,
        sheet: PageSize,
        canvas: XpsCanvas,
    ) {
        val markup = Bytes(canvas.out.size + 256)
        markup.ascii("<FixedPage xmlns=\"$NAMESPACE\" xml:lang=\"und\"").size(sheet)
        // The format counts in 96ths of an inch: points inside
        markup.ascii("><Canvas RenderTransform=\"1.33333333,0,0,1.33333333,0,0\">")
        markup.bytes(canvas.out).ascii("</Canvas></FixedPage>")
        zip.deflated("$PAGES/$part.fpage", markup)
        relationships("$PAGES/_rels/$part.fpage.rels", canvas.resources.map { "$NAMESPACE/required-resource" to it })
    }

    private fun Bytes.size(sheet: PageSize): Bytes =
        ascii(" Width=\"")
            .number(sheet.width * UNITS_PER_POINT)
            .ascii("\" Height=\"")
            .number(sheet.height * UNITS_PER_POINT)
            .ascii("\"")

    // ------------------------------------------------------------ end

    override fun finish() {
        checkOpen()
        check(!isDrawing) { "The document cannot finish while a page is drawn" }
        check(pageCount > 0) { "A document needs at least one page" }
        val pages = front + body
        val order = sheets.order(pages.size)
        check(order.isNotEmpty()) { "None of the document's pages is kept" }
        isFinished = true
        for (font in fonts) if (font.isUsed) zip.deflated(font.uri, font.write())

        val document = Bytes().ascii("<FixedDocument xmlns=\"$NAMESPACE\">")
        for (place in order) {
            val page = pages[place]
            document.ascii("<PageContent Source=\"$PAGES/${page.part}.fpage\"").size(page.sheet).ascii("/>")
        }
        zip.deflated(DOCUMENT, document.ascii("</FixedDocument>"))
        val restricted = fonts.filter { it.isUsed && it.file.isForPrintOnly }
        relationships(
            "/Documents/1/_rels/FixedDocument.fdoc.rels",
            restricted.map {
                "$NAMESPACE/restricted-font" to
                    it.uri
            },
        )
        val sequence = Bytes().ascii("<FixedDocumentSequence xmlns=\"$NAMESPACE\">")
        zip.deflated(SEQUENCE, sequence.ascii("<DocumentReference Source=\"$DOCUMENT\"/></FixedDocumentSequence>"))
        relationships("/_rels/.rels", listOf("$NAMESPACE/fixedrepresentation" to SEQUENCE))
        val types = Bytes().ascii("<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">")
        for ((extension, type) in CONTENT_TYPES) {
            types.ascii("<Default Extension=\"$extension\" ContentType=\"$type\"/>")
        }
        zip.deflated("/[Content_Types].xml", types.ascii("</Types>"))
        zip.finish()
    }

    private fun relationships(
        part: String,
        targets: List<Pair<String, String>>,
    ) {
        if (targets.isEmpty()) return
        val out =
            Bytes().ascii(
                "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">",
            )
        targets.forEachIndexed { i, (type, target) ->
            out.ascii("<Relationship Id=\"R$i\" Type=\"$type\" Target=\"$target\"/>")
        }
        zip.deflated(part, out.ascii("</Relationships>"))
    }

    private companion object {
        const val CMYK = 4
        const val UNITS_PER_POINT = 96.0 / 72
        const val NAMESPACE = "http://schemas.microsoft.com/xps/2005/06"
        const val SEQUENCE = "/FixedDocumentSequence.fdseq"
        const val DOCUMENT = "/Documents/1/FixedDocument.fdoc"
        const val PAGES = "/Documents/1/Pages"
        val CONTENT_TYPES =
            listOf(
                "rels" to "application/vnd.openxmlformats-package.relationships+xml",
                "fdseq" to "application/vnd.ms-package.xps-fixeddocumentsequence+xml",
                "fdoc" to "application/vnd.ms-package.xps-fixeddocument+xml",
                "fpage" to "application/vnd.ms-package.xps-fixedpage+xml",
                "odttf" to "application/vnd.ms-package.obfuscated-opentype",
                "png" to "image/png",
                "jpg" to "image/jpeg",
            )
    }
}

/** What goes up in [height] points goes down. */
internal fun upsideDown(height: Float): PageMatrix = PageMatrix(1f, 0f, 0f, -1f, 0f, height)

/** A font of an XPS document, whose glyphs keep their numbers. */
internal class XpsFont(
    owner: XpsWriter,
    index: Int,
    file: FontFile,
) : DocumentFont(owner, file) {
    // The name is a GUID, and the key the font is scrambled with: the same for the same document
    private val key = ByteArray(KEY_SIZE)

    val uri: String

    private val used = HashSet<Int>()

    val isUsed: Boolean get() = used.isNotEmpty()

    init {
        var hash = SEED + index
        for (c in file.postScriptName) hash = hash * PRIME + c.code
        for (i in key.indices) {
            hash = hash * PRIME + i
            key[i] = (hash ushr SHIFT).toByte()
        }
        val hex = Bytes().apply { for (b in key) hex(b.toInt()) }.toByteArray().decodeToString()
        val guid =
            buildString {
                hex.forEachIndexed { i, c ->
                    if (i == 8 || i == 12 || i == 16 || i == 20) append('-')
                    append(c)
                }
            }
        uri = "/Resources/Fonts/$guid.odttf"
    }

    fun use(glyph: Int) {
        used += glyph
    }

    fun write(): Bytes {
        val font = file.keeping(used)
        for (i in 0 until 2 * KEY_SIZE) {
            font[i] = (font[i].toInt() xor key[KEY_SIZE - 1 - i % KEY_SIZE].toInt()).toByte()
        }
        return Bytes(font.size).bytes(font)
    }

    private companion object {
        const val KEY_SIZE = 16
        const val SEED = 0x2545F4914F6CDD1DL
        const val PRIME = 1_099_511_628_211L
        const val SHIFT = 40
    }
}

/** Markup that each page showing it repeats: the format can only share brushes, which printers may turn into pixels. */
internal class XpsDrawing(
    owner: XpsWriter,
    val width: Float,
    val height: Float,
    val markup: Bytes,
    val resources: Set<String>,
) : DocumentDrawing(owner)
