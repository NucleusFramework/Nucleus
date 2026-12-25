@file:Suppress("MagicNumber") // Quarter turns

package dev.nucleusframework.document

/** For `nucleus.print` alone: it may change in any release. */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR, message = "Made for nucleus.print: it may change in any release.")
@Retention(AnnotationRetention.BINARY)
public annotation class InternalNucleusDocumentApi

/** How the pages of a document go on a printer's sheets: which ones, in what order, and where on the paper. */
@InternalNucleusDocumentApi
public interface PageSheets {
    /** The last page comes out first. */
    public val isReversed: Boolean

    /** The sheet a page of [size] goes on. */
    public fun place(size: PageSize): PageOnSheet

    /** Whether the page at [place], of a document of [count], is printed. */
    public fun keeps(
        place: Int,
        count: Int,
    ): Boolean
}

/** A sheet of paper, and the transformation of a page's coordinates into its own (both go up). */
@InternalNucleusDocumentApi
public class PageOnSheet(
    public val sheet: PageSize,
    public val matrix: PageMatrix,
)

/** A [PdfWriter] whose pages go on [sheets]. */
@InternalNucleusDocumentApi
public fun pdfForSheets(
    output: DocumentOutput,
    sheets: PageSheets,
): DocumentWriter<PageCanvas> = PdfWriter(output, PdfWriterOptions(), sheets)

/** An [XpsWriter] whose pages go on [sheets]. */
@InternalNucleusDocumentApi
public fun xpsForSheets(
    output: DocumentOutput,
    sheets: PageSheets,
): DocumentWriter<PageCanvas> = XpsWriter(output, sheets)

/** A page turned clockwise by [rotation] degrees: its size, and the transformation of its coordinates. */
internal fun PageSize.turned(rotation: Int): Pair<PageSize, PageMatrix> =
    when ((rotation % 360 + 360) % 360) {
        90 -> PageSize(height, width) to PageMatrix(0f, -1f, 1f, 0f, 0f, width)
        180 -> this to PageMatrix(-1f, 0f, 0f, -1f, width, height)
        270 -> PageSize(height, width) to PageMatrix(0f, 1f, -1f, 0f, height, 0f)
        else -> this to PageMatrix.Identity
    }

/** The places kept among [count], in the order they are printed. */
@OptIn(InternalNucleusDocumentApi::class)
internal fun PageSheets?.order(count: Int): List<Int> {
    if (this == null) return List(count) { it }
    val kept = (0 until count).filter { keeps(it, count) }
    return if (isReversed) kept.asReversed() else kept
}
