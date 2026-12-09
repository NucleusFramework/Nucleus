package dev.nucleusframework.pdf.internal

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * The text of each rect of a page's text layout, as `FPDFText_GetBoundedText` gives it, from the
 * characters the layout already read ([codepoints], [charBoxes] in left, bottom, right, top
 * order, [originY]).
 *
 * PDFium's `GetTextByRect` walks every character of the page for every rect, and a page whose
 * glyphs are separate text objects has about as many rects as characters: 3 500 × 2 900 tests,
 * 44 ms for one page of a book. Here a grid over the page finds the characters that meet a rect,
 * and the effect of the characters in between (a kept space, a line break) is read from a
 * prefix count, so a rect costs what it matches. The rule is PDFium's, line for line
 * (core/fpdftext/cpdf_textpage.cpp, `GetTextByPredicate` + `IsRectIntersect`);
 * `PdfiumEngineTextTest` checks the result against PDFium itself.
 */
internal class PdfiumRectText(
    private val codepoints: IntArray,
    private val charBoxes: FloatArray,
    private val originY: FloatArray,
) {
    private val count = codepoints.size

    /** `nonSpaces[i]`: characters before [i] that are not a space. */
    private val nonSpaces =
        IntArray(count + 1).also { prefix ->
            for (i in 0 until count) prefix[i + 1] = prefix[i] + if (codepoints[i] == SPACE) 0 else 1
        }

    // The grid: characters that can meet a rect (a box with an area) by cell, as linked lists.
    private var minX = Float.MAX_VALUE
    private var minY = Float.MAX_VALUE
    private var cellWidth = 1f
    private var cellHeight = 1f
    private var columns = 1
    private var rows = 1
    private var cellHead = IntArray(1) { -1 }
    private var nextInCell = IntArray(count)
    private var charOfEntry = IntArray(count)
    private var entries = 0

    /** Characters spanning too many cells to be filed: tested against every rect. */
    private var wide = IntArray(0)
    private var wideCount = 0

    /** The matches of the rect being read, reused from rect to rect. */
    private var found = IntArray(INITIAL_FOUND)

    init {
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        var filed = 0
        for (i in 0 until count) {
            if (!hasArea(i)) continue
            filed++
            minX = minOf(minX, left(i))
            minY = minOf(minY, bottom(i))
            maxX = maxOf(maxX, right(i))
            maxY = maxOf(maxY, top(i))
        }
        if (filed > 0) {
            val side = ceil(sqrt(filed.toDouble())).toInt().coerceIn(1, MAX_SIDE)
            columns = side
            rows = side
            cellWidth = ((maxX - minX) / columns).takeIf { it > 0f && it.isFinite() } ?: 1f
            cellHeight = ((maxY - minY) / rows).takeIf { it > 0f && it.isFinite() } ?: 1f
            cellHead = IntArray(columns * rows) { -1 }
            for (i in 0 until count) if (hasArea(i)) file(i)
        }
    }

    /** The text of the rect whose edges are [rl], [rb], [rr], [rt] (in any order). */
    fun text(
        rl0: Float,
        rb0: Float,
        rr0: Float,
        rt0: Float,
    ): String {
        // Normalized, as CFX_FloatRect::Intersect does.
        val rl = minOf(rl0, rr0)
        val rr = maxOf(rl0, rr0)
        val rb = minOf(rb0, rt0)
        val rt = maxOf(rb0, rt0)
        val matchCount = matches(rl, rb, rr, rt)
        if (matchCount == 0) return ""
        val out = StringBuilder()
        var posY = 0f
        var containsPrevious = false
        var addLineFeed = false
        var previous = -1
        for (m in 0 until matchCount) {
            val j = found[m]
            // The characters between the previous match and this one, none of them a match.
            val gapStart = previous + 1
            if (gapStart < j) {
                val firstIsSpace = codepoints[gapStart] == SPACE
                if (firstIsSpace) {
                    if (containsPrevious) {
                        out.append(' ')
                        addLineFeed = false
                    }
                } else {
                    addLineFeed = true
                }
                containsPrevious = false
                if (nonSpaces[j] - nonSpaces[gapStart + 1] > 0) addLineFeed = true
            }
            if (abs(posY - originY[j]) > 0f && !containsPrevious && addLineFeed) {
                posY = originY[j]
                if (out.isNotEmpty()) out.append("\r\n")
            }
            containsPrevious = true
            addLineFeed = false
            PdfiumEngine.appendUtf16(out, codepoints[j])
            previous = j
        }
        // A space right after the last match is kept.
        if (previous + 1 < count && codepoints[previous + 1] == SPACE) out.append(' ')
        return out.toString()
    }

    /** Puts the characters meeting the rect in [found], in page order, and returns how many. */
    private fun matches(
        rl: Float,
        rb: Float,
        rr: Float,
        rt: Float,
    ): Int {
        if (!(rl < rr && rb < rt)) return 0 // an empty rect meets nothing
        var n = 0

        fun add(i: Int) {
            if (n == found.size) found = found.copyOf(found.size * 2)
            found[n++] = i
        }
        for (r in row(rb)..row(rt)) {
            for (c in column(rl)..column(rr)) {
                var entry = cellHead[r * columns + c]
                while (entry >= 0) {
                    val i = charOfEntry[entry]
                    if (meets(i, rl, rb, rr, rt)) add(i)
                    entry = nextInCell[entry]
                }
            }
        }
        for (w in 0 until wideCount) if (meets(wide[w], rl, rb, rr, rt)) add(wide[w])
        if (n <= 1) return n
        // A character spanning several cells is found once per cell.
        found.sort(0, n)
        var distinct = 1
        for (k in 1 until n) if (found[k] != found[k - 1]) found[distinct++] = found[k]
        return distinct
    }

    /** Files character [i] in every cell it spans, or among the [wide] ones. */
    private fun file(i: Int) {
        val c0 = column(left(i))
        val c1 = column(right(i))
        val r0 = row(bottom(i))
        val r1 = row(top(i))
        if ((c1 - c0 + 1).toLong() * (r1 - r0 + 1) > MAX_CELLS_PER_CHAR) {
            if (wideCount == wide.size) wide = wide.copyOf(maxOf(INITIAL_FOUND, wide.size * 2))
            wide[wideCount++] = i
            return
        }
        for (r in r0..r1) {
            for (c in c0..c1) {
                val cell = r * columns + c
                if (entries == charOfEntry.size) {
                    val grown = maxOf(INITIAL_FOUND, entries * 2)
                    charOfEntry = charOfEntry.copyOf(grown)
                    nextInCell = nextInCell.copyOf(grown)
                }
                charOfEntry[entries] = i
                nextInCell[entries] = cellHead[cell]
                cellHead[cell] = entries++
            }
        }
    }

    /** IsRectIntersect: the intersection of the normalized boxes is not empty. */
    private fun meets(
        i: Int,
        rl: Float,
        rb: Float,
        rr: Float,
        rt: Float,
    ): Boolean = maxOf(rl, left(i)) < minOf(rr, right(i)) && maxOf(rb, bottom(i)) < minOf(rt, top(i))

    private fun hasArea(i: Int): Boolean = left(i) < right(i) && bottom(i) < top(i)

    // charBoxes holds left, bottom, right, top per character, as PDFium gives them (not normalized).
    private fun left(i: Int) = minOf(charBoxes[i * BOX + LEFT], charBoxes[i * BOX + RIGHT])

    private fun right(i: Int) = maxOf(charBoxes[i * BOX + LEFT], charBoxes[i * BOX + RIGHT])

    private fun bottom(i: Int) = minOf(charBoxes[i * BOX + BOTTOM], charBoxes[i * BOX + TOP])

    private fun top(i: Int) = maxOf(charBoxes[i * BOX + BOTTOM], charBoxes[i * BOX + TOP])

    private fun column(x: Float): Int = cell(x, minX, cellWidth, columns)

    private fun row(y: Float): Int = cell(y, minY, cellHeight, rows)

    private fun cell(
        v: Float,
        origin: Float,
        size: Float,
        cells: Int,
    ): Int {
        val index = ((v - origin) / size)
        return when {
            index.isNaN() || index < 0f -> 0
            index >= cells -> cells - 1
            else -> index.toInt()
        }
    }

    private companion object {
        const val SPACE = ' '.code
        const val MAX_SIDE = 128
        const val MAX_CELLS_PER_CHAR = 64L
        const val INITIAL_FOUND = 16
        const val BOX = 4
        const val LEFT = 0
        const val BOTTOM = 1
        const val RIGHT = 2
        const val TOP = 3
    }
}
