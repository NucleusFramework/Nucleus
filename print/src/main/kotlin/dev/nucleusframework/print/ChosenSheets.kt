package dev.nucleusframework.print

import dev.nucleusframework.document.InternalNucleusDocumentApi
import dev.nucleusframework.document.PageMatrix
import dev.nucleusframework.document.PageOnSheet
import dev.nucleusframework.document.PageSheets
import dev.nucleusframework.document.PageSize
import kotlin.math.abs

/** What the user chose in the dialog, as far as the document follows it. */
internal class Sheet(
    val size: PageSize,
    /** 1 for the size a page has. */
    val scale: Float = 1f,
    val isReversed: Boolean = false,
    val parity: Parity = Parity.ALL,
    /** Pages from 0; none for all. */
    val ranges: List<IntRange> = emptyList(),
)

/** Which of the chosen pages come out, counted from 1. The order is the native bridge's. */
internal enum class Parity { ALL, ODD, EVEN }

@OptIn(InternalNucleusDocumentApi::class)
internal class ChosenSheets(
    private val sheet: Sheet,
    private val scaling: PrintScaling,
    /** A wide page on a tall paper gets a wide sheet, which the printer turns; or is turned on the tall one. */
    private val turnsSheets: Boolean,
) : PageSheets {
    override val isReversed: Boolean get() = sheet.isReversed

    override fun place(size: PageSize): PageOnSheet {
        val paper = sheet.size
        val isAcross = (size.width > size.height) != (paper.width > paper.height) && size.width != size.height
        val turned = PageSize(paper.height, paper.width)
        if (!isAcross) return PageOnSheet(paper, centered(size, paper))
        if (turnsSheets) return PageOnSheet(turned, centered(size, turned))
        // A quarter to the left: what went right goes up
        val turn = PageMatrix(0f, 1f, -1f, 0f, paper.width, 0f)
        return PageOnSheet(paper, centered(size, turned).then(turn))
    }

    private fun centered(
        size: PageSize,
        paper: PageSize,
    ): PageMatrix {
        val fit = minOf(paper.width / size.width, paper.height / size.height)
        val wanted =
            when (scaling) {
                PrintScaling.ShrinkToFit -> minOf(1f, fit)
                PrintScaling.Fit -> fit
                PrintScaling.ActualSize -> 1f
            } * sheet.scale
        // An A4 page and an A4 paper differ by what their sizes are rounded to
        val scale = if (abs(wanted - 1) < ROUNDING) 1f else wanted
        val x = (paper.width - size.width * scale) / 2
        val y = (paper.height - size.height * scale) / 2
        return PageMatrix(scale, 0f, 0f, scale, x, y)
    }

    override fun keeps(
        place: Int,
        count: Int,
    ): Boolean {
        if (!isChosen(place)) return false
        if (sheet.parity == Parity.ALL) return true
        val isOdd = (0 until place).count(::isChosen) % 2 == 0
        return isOdd == (sheet.parity == Parity.ODD)
    }

    private fun isChosen(place: Int): Boolean = sheet.ranges.isEmpty() || sheet.ranges.any { place in it }

    fun isEmpty(count: Int): Boolean = (0 until count).none { keeps(it, count) }

    private companion object {
        const val ROUNDING = 0.002f
    }
}
