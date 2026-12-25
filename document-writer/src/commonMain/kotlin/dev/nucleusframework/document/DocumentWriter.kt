package dev.nucleusframework.document

/**
 * Writes a document, page after page, whatever its format: a [PdfWriter] or an [XpsWriter]. Code that draws for both
 * takes a `DocumentWriter<PageCanvas>`.
 *
 * It draws; it does not lay out: texts come already broken into lines and, beyond plain labels, shaped
 * ([PageCanvas.glyphs]).
 */
public sealed interface DocumentWriter<out C : PageCanvas> {
    /** How many pages are written: the index of the next one. */
    public val pageCount: Int

    /**
     * Embeds a TrueType or OpenType font; [bytes] must not change until [finish].
     * [collectionIndex] chooses one in a `.ttc`. Variable fonts give their default instance.
     * Throws [DocumentFontException] when it cannot be read, or forbids embedding.
     *
     * Embed a font once per document, whatever the number of pages.
     */
    public fun font(
        bytes: ByteArray,
        collectionIndex: Int = 0,
    ): DocumentFont

    /** Adds a JPEG, stored as it is. Throws [DocumentImageException] when it is not one readers decode. */
    public fun jpeg(bytes: ByteArray): DocumentImage

    /** Adds a PNG, transparency included. Throws [DocumentImageException] when it is corrupt. */
    public fun png(bytes: ByteArray): DocumentImage

    /** Adds an image from its pixels: R,G,B,A bytes, not premultiplied, from the top left, row by row. */
    public fun image(
        width: Int,
        height: Int,
        rgba: ByteArray,
    ): DocumentImage

    /**
     * A drawing of [width] by [height] points that many pages show ([PageCanvas.drawing]): an ornament, a letterhead.
     * Make it before the page. A PDF holds it once.
     */
    public fun drawing(
        width: Float,
        height: Float,
        draw: C.() -> Unit,
    ): DocumentDrawing

    /**
     * Adds a page that [draw] fills, and gives its index. [rotation] (a multiple of 90, clockwise)
     * turns it for the reader without changing its coordinates.
     *
     * For a printer: [trim] is the page once cut, and [bleed] how far around it is drawn, both
     * inside the page. An XPS document does not tell them.
     *
     * The pages [isFront] come before all the others, whenever they are written: a table of contents
     * is known once the text is. A page's index stays the one given here.
     */
    @Suppress("LongParameterList") // What a page is.
    public fun page(
        size: PageSize,
        rotation: Int = 0,
        trim: PageRectangle? = null,
        bleed: PageRectangle? = null,
        isFront: Boolean = false,
        draw: C.() -> Unit,
    ): Int

    /**
     * Writes what is left. The document must have a page; otherwise this throws and what is missing can be added.
     * Nothing can be added after it.
     */
    public fun finish()
}

/** An image of one document, to draw with [PageCanvas.image] as often as needed: it is stored once. */
public sealed class DocumentImage(
    internal val owner: Any,
    /** In pixels. */
    public val width: Int,
    /** In pixels. */
    public val height: Int,
)

internal class PdfImage(
    owner: PdfWriter,
    val id: Int,
    width: Int,
    height: Int,
    val hasAlpha: Boolean,
) : DocumentImage(owner, width, height)

internal class XpsImage(
    owner: XpsWriter,
    val uri: String,
    width: Int,
    height: Int,
) : DocumentImage(owner, width, height)

/** What [DocumentWriter.drawing] made, for [PageCanvas.drawing] to show. */
public sealed class DocumentDrawing(
    internal val owner: Any,
)

/** Throws for a page that cannot be: common to all formats. */
internal fun checkPage(
    size: PageSize,
    rotation: Int,
    trim: PageRectangle?,
    bleed: PageRectangle?,
) {
    require(rotation % QUARTER == 0) { "A page turns by quarters, was $rotation degrees" }
    val whole = PageRectangle(0f, 0f, size.width, size.height)
    require(bleed == null || bleed in whole) { "The bleed $bleed goes out of the page" }
    require(trim == null || trim in (bleed ?: whole)) {
        "The trim $trim goes out of the ${if (bleed == null) "page" else "bleed"}"
    }
}

private operator fun PageRectangle.contains(other: PageRectangle): Boolean =
    other.left >= left && other.bottom >= bottom && other.right <= right && other.top <= top

private const val QUARTER = 90
