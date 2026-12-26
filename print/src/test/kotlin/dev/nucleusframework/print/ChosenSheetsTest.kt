package dev.nucleusframework.print

import dev.nucleusframework.document.InternalNucleusDocumentApi
import dev.nucleusframework.document.PageSize
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(InternalNucleusDocumentApi::class)
class ChosenSheetsTest {
    private val a4 = PageSize(595f, 842f)

    @Test
    fun aPageOfThePapersSizeStaysAsItIs() {
        for (scaling in PrintScaling.entries) {
            val placed = ChosenSheets(Sheet(a4), scaling, turnsSheets = true).place(PageSize.A4)
            assertEquals(1f, placed.matrix.a, "$scaling")
            assertTrue(abs(placed.matrix.e) < 0.2f && abs(placed.matrix.f) < 0.2f)
        }
    }

    @Test
    fun aPageIsCenteredAtTheSizeAsked() {
        val small = PageSize(200f, 300f)
        val large = PageSize(1190f, 1684f)

        fun scale(
            scaling: PrintScaling,
            page: PageSize,
            scale: Float = 1f,
        ): Float {
            val matrix = ChosenSheets(Sheet(a4, scale), scaling, turnsSheets = true).place(page).matrix
            assertEquals(a4.width / 2, page.width / 2 * matrix.a + matrix.e, 0.01f)
            assertEquals(a4.height / 2, page.height / 2 * matrix.d + matrix.f, 0.01f)
            return matrix.a
        }
        assertEquals(listOf(1f, 842f / 300, 1f), PrintScaling.entries.map { scale(it, small) })
        assertEquals(listOf(0.5f, 0.5f, 1f), PrintScaling.entries.map { scale(it, large) })
        assertEquals(0.25f, scale(PrintScaling.ShrinkToFit, large, scale = 0.5f))
    }

    @Test
    fun aWidePageTurnsOrTurnsItsSheet() {
        val wide = PageSize(842f, 595f)
        val onWide = ChosenSheets(Sheet(a4), PrintScaling.ShrinkToFit, turnsSheets = true).place(wide)
        assertEquals(PageSize(842f, 595f), onWide.sheet)
        assertEquals(listOf(1f, 0f, 0f, 1f, 0f, 0f), with(onWide.matrix) { listOf(a, b, c, d, e, f) })
        val onTall = ChosenSheets(Sheet(a4), PrintScaling.ShrinkToFit, turnsSheets = false).place(wide)
        assertEquals(a4, onTall.sheet)
        // Its right edge is at the top, its top on the left
        val matrix = onTall.matrix
        assertEquals(
            0f to 842f,
            matrix.a * 842 + matrix.c * 595 + matrix.e to matrix.b * 842 + matrix.d * 595 + matrix.f,
        )
        assertEquals(595f to 0f, matrix.e to matrix.f)
    }

    @Test
    fun onlyTheChosenPagesAreKept() {
        fun kept(sheet: Sheet) =
            ChosenSheets(sheet, PrintScaling.Fit, turnsSheets = true).let { sheets ->
                (0 until 8).filter { sheets.keeps(it, 8) }
            }
        assertEquals((0 until 8).toList(), kept(Sheet(a4)))
        assertEquals(listOf(1, 2, 3, 6), kept(Sheet(a4, ranges = listOf(1..3, 6..6))))
        // Odd and even count what comes out, not what is left behind
        assertEquals(listOf(1, 3), kept(Sheet(a4, parity = Parity.ODD, ranges = listOf(1..3, 6..6))))
        assertEquals(listOf(2, 6), kept(Sheet(a4, parity = Parity.EVEN, ranges = listOf(1..3, 6..6))))
        assertTrue(ChosenSheets(Sheet(a4, ranges = listOf(20..30)), PrintScaling.Fit, true).isEmpty(8))
    }
}
