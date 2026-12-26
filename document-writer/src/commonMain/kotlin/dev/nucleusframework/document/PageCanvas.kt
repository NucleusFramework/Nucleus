package dev.nucleusframework.document

import dev.nucleusframework.document.internal.forEachCodePoint

/**
 * Draws on a page, whatever the format of its document. The origin is the bottom left corner, y goes up, the unit is
 * the point. Usable only inside the block that receives it.
 *
 * What it is given is checked first: a call that throws [IllegalArgumentException] drew nothing.
 */
@Suppress("TooManyFunctions") // One per drawing operation.
public sealed class PageCanvas(
    /** The width of the page, in points. */
    public val width: Float,
    /** Its height. */
    public val height: Float,
) {
    internal abstract val owner: Any

    internal abstract fun checkOpen()

    /** Keeps the transformation, clip and opacity of the moment, for [restore] to put back: see [state]. */
    internal abstract fun save()

    internal abstract fun restore()

    /** Applies [matrix] to all that follows. */
    public abstract fun transform(matrix: PageMatrix)

    /** Limits all that follows to the inside of [path]. */
    public abstract fun clip(
        path: PagePath,
        evenOdd: Boolean = false,
    )

    /** Sets the opacity of fills (texts and images included) and strokes that follow, 0 to 1. */
    public abstract fun opacity(
        fill: Float,
        stroke: Float = fill,
    )

    /** Fills [path] with [paint]; [evenOdd] leaves holes where outlines overlap. */
    public abstract fun fill(
        path: PagePath,
        paint: PagePaint = PagePaint.Black,
        evenOdd: Boolean = false,
    )

    /** Draws along [path]. */
    public abstract fun stroke(
        path: PagePath,
        paint: PagePaint = PagePaint.Black,
        stroke: PageStroke = PageStroke(),
    )

    /** Draws [image] stretched over [rectangle]. */
    public abstract fun image(
        image: DocumentImage,
        rectangle: PageRectangle,
    )

    /** Shows [drawing] with its bottom left corner at ([x], [y]), as large as [scale] tells. */
    public abstract fun drawing(
        drawing: DocumentDrawing,
        x: Float,
        y: Float,
        scale: Float = 1f,
    )

    /**
     * Draws [glyphs], as a shaper placed them for [font] at [size], from the baseline point
     * ([x], [y]). [text] is what they say, in reading order, whichever way it runs: each glyph
     * points into it. List the glyphs from left to right, as shapers give them.
     *
     * When a line takes several calls, make them from left to right as well, whatever the
     * language: drawn from the right, Apple's readers take the line for several.
     */
    @Suppress("LongParameterList") // What a run of glyphs is.
    public abstract fun glyphs(
        font: DocumentFont,
        size: Float,
        x: Float,
        y: Float,
        text: String,
        glyphs: List<PageGlyph>,
        paint: PagePaint = PagePaint.Black,
    )

    /**
     * Draws [text] from the baseline point ([x], [y]) and gives where it ends. A convenience for
     * labels: characters one after the other, left to right, without kerning, ligatures, vowel
     * marks placement or right-to-left order. Shape anything else and draw it with [glyphs].
     *
     * Throws [IllegalArgumentException] when [font] lacks a character ([DocumentFont.missing]).
     */
    @Suppress("LongParameterList") // What a line of text is.
    public fun text(
        font: DocumentFont,
        size: Float,
        x: Float,
        y: Float,
        text: String,
        paint: PagePaint = PagePaint.Black,
    ): Float {
        checkOpen()
        checkText(font, size, x, y)
        val missing = font.missing(text)
        require(missing.isEmpty()) { "$font has no glyph for ${DocumentFont.describe(missing)}" }
        val glyphs = ArrayList<PageGlyph>(text.length)
        var units = 0L
        text.forEachCodePoint { codePoint, start, end ->
            val glyph = font.glyph(codePoint)
            glyphs += PageGlyph(glyph, (units.toDouble() * size / font.file.unitsPerEm).toFloat(), 0f, start, end)
            units += font.file.advance(glyph)
        }
        glyphs(font, size, x, y, text, glyphs, paint)
        return x + (units.toDouble() * size / font.file.unitsPerEm).toFloat()
    }

    internal fun checkText(
        font: DocumentFont,
        size: Float,
        x: Float,
        y: Float,
    ) {
        require(font.owner === owner) { "$font belongs to another document" }
        positive(size, "size")
        coordinate(x, "x")
        coordinate(y, "y")
    }

    internal fun checkGlyph(
        font: DocumentFont,
        glyph: PageGlyph,
        x: Float,
        y: Float,
        text: String,
    ) {
        require(glyph.id in 0 until font.glyphCount) { "$font has ${font.glyphCount} glyphs, no number ${glyph.id}" }
        font.file.check(glyph.id)
        require(glyph.textEnd <= text.length) { "A glyph's text ends at ${glyph.textEnd} of ${text.length}" }
        require(glyph.textEnd - glyph.textStart <= DocumentFont.MAX_GLYPH_TEXT) {
            "A glyph cannot stand for over ${DocumentFont.MAX_GLYPH_TEXT} characters"
        }
        coordinate(x + glyph.x, "A glyph's x")
        coordinate(y + glyph.y, "A glyph's y")
    }
}

/** Runs [block], then puts back the transformation, clip, opacity and blend mode it found. */
public fun <C : PageCanvas> C.state(block: C.() -> Unit) {
    save()
    try {
        block()
    } finally {
        restore()
    }
}
