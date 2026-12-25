package dev.nucleusframework.document

import dev.nucleusframework.document.internal.codePointName
import dev.nucleusframework.document.internal.font.FontFile
import dev.nucleusframework.document.internal.forEachCodePoint

/**
 * A font embedded in one [DocumentWriter]'s document, with only the glyphs the document uses. Its
 * numbers (glyphs, metrics) are the font file's, so what a shaper gives for that file fits.
 */
public sealed class DocumentFont(
    internal val owner: Any,
    internal val file: FontFile,
) {
    /** How many glyphs the font file has: a glyph's number is below. */
    public val glyphCount: Int get() = file.glyphCount

    /** The name the font gives itself. */
    public val postScriptName: String get() = file.postScriptName

    /** How far letters rise above the baseline, for a size of 1 point. */
    public val ascent: Float get() = file.ascent.toFloat() / file.unitsPerEm

    /** How far they go under it: usually negative, for a size of 1 point. */
    public val descent: Float get() = file.descent.toFloat() / file.unitsPerEm

    /** The height of capitals, for a size of 1 point. */
    public val capHeight: Float get() = file.capHeight.toFloat() / file.unitsPerEm

    /** The glyph of [codePoint], or 0 when the font has none. */
    public fun glyph(codePoint: Int): Int = file.glyph(codePoint)

    /** The width of [glyph], for a size of 1 point. */
    public fun advance(glyph: Int): Float {
        require(glyph in 0 until glyphCount) { "$postScriptName has $glyphCount glyphs, no number $glyph" }
        return file.advance(glyph).toFloat() / file.unitsPerEm
    }

    /** The code points of [text] the font has no glyph for, each once: what needs another font. */
    public fun missing(text: String): Set<Int> {
        val out = LinkedHashSet<Int>()
        text.forEachCodePoint { codePoint, _, _ -> if (glyph(codePoint) == 0) out += codePoint }
        return out
    }

    /** The width of [text] at [size] as [PageCanvas.text] draws it: glyph after glyph, not shaped. */
    public fun measure(
        text: String,
        size: Float,
    ): Float {
        positive(size, "size")
        var units = 0L
        text.forEachCodePoint { codePoint, _, _ -> units += file.advance(glyph(codePoint)) }
        return (units.toDouble() * size / file.unitsPerEm).toFloat()
    }

    override fun toString(): String = "DocumentFont($postScriptName)"

    internal companion object {
        /** Longest text one glyph stands for (a PDF string of a CMap holds 512 bytes). */
        internal const val MAX_GLYPH_TEXT = 256

        internal fun describe(codePoints: Collection<Int>): String =
            codePoints.take(MAX_LISTED).joinToString { codePointName(it) } +
                if (codePoints.size > MAX_LISTED) ", …" else ""

        private const val MAX_LISTED = 8
    }
}

/**
 * A glyph placed by a shaper: number [id] of the font, at ([x], [y]) from the run's origin.
 *
 * It stands for the characters [textStart] until [textEnd] of the run's text, its cluster. Glyphs
 * of one cluster (a letter and its vowel points, a ligature) give the same range; that is what
 * makes the text of the PDF searchable. Glyphs that stand for nothing give an empty range.
 */
public class PageGlyph(
    /** Its number in the font file. */
    public val id: Int,
    /** From the run's origin, in points. */
    public val x: Float,
    /** From the run's baseline, upwards, in points. */
    public val y: Float = 0f,
    /** Where its characters start in the run's text. */
    public val textStart: Int,
    /** Where they end, exclusive. */
    public val textEnd: Int,
) {
    init {
        require(textStart in 0..textEnd) { "A glyph's text range is $textStart until $textEnd" }
    }
}
