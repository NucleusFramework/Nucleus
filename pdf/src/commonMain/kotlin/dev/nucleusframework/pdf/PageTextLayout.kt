// Packed arrays: 4 floats per box.
@file:Suppress("MagicNumber")

package dev.nucleusframework.pdf

/**
 * Extracted text geometry of a single page, at two granularities:
 *  - **rect-level**: line-level runs from `FPDFText_GetRect` with their bounded UTF-8 text
 *    (useful for whole-page text extraction and coarse overlays)
 *  - **char-level**: per-glyph codepoint + bounding box from `FPDFText_GetCharBox`
 *    (used by the precision selection overlay — one composable per character)
 *
 * Coordinates are in PDF page points with origin at the bottom-left of the page.
 */
public class PageTextLayout internal constructor(
    public val pageIndex: Int,
    public val pageSize: PageSize,
    internal val rectBoxes: FloatArray, // 4 × rectCount: [left, bottom, right, top]
    internal val rectTexts: Array<String>,
    internal val charCodepoints: IntArray, // N
    internal val charBoxes: FloatArray, // 4 × N: [left, bottom, right, top]
) {
    /** Number of line-level text runs. */
    public val rectCount: Int get() = rectTexts.size

    /** Number of characters on the page, in UTF-16 code units (see [codepoint]). */
    public val charCount: Int get() = charCodepoints.size

    /** Left edge of text run [index], in points. */
    public fun left(index: Int): Float = rectBoxes[index * 4]

    /** Bottom edge of text run [index], in points. */
    public fun bottom(index: Int): Float = rectBoxes[index * 4 + 1]

    /** Right edge of text run [index], in points. */
    public fun right(index: Int): Float = rectBoxes[index * 4 + 2]

    /** Top edge of text run [index], in points. */
    public fun top(index: Int): Float = rectBoxes[index * 4 + 3]

    /** Text of run [index]. */
    public fun text(index: Int): String = rectTexts[index]

    /**
     * Character [index] as PDFium indexes them: a UTF-16 code unit, so a character outside the
     * BMP is two consecutive entries (its surrogates) and the indices follow the page text.
     */
    public fun codepoint(index: Int): Int = charCodepoints[index]

    /** Left edge of character [index], in points. */
    public fun charLeft(index: Int): Float = charBoxes[index * 4]

    /** Bottom edge of character [index], in points. */
    public fun charBottom(index: Int): Float = charBoxes[index * 4 + 1]

    /** Right edge of character [index], in points. */
    public fun charRight(index: Int): Float = charBoxes[index * 4 + 2]

    /** Top edge of character [index], in points. */
    public fun charTop(index: Int): Float = charBoxes[index * 4 + 3]

    /** Holds [Empty]. */
    public companion object {
        /** A layout with no text, for pages that cannot be read. */
        public val Empty: PageTextLayout =
            PageTextLayout(
                pageIndex = -1,
                pageSize = PageSize(0f, 0f),
                rectBoxes = FloatArray(0),
                rectTexts = emptyArray(),
                charCodepoints = IntArray(0),
                charBoxes = FloatArray(0),
            )
    }
}
