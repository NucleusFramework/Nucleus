package dev.nucleusframework.window.tao

import androidx.compose.ui.input.pointer.PointerIcon
import java.awt.Cursor
import kotlin.test.Test
import kotlin.test.assertEquals

/** Cursor assertions are on the exact sequence sent to the platform, so a redundant update fails too. */
class TaoDragCursorTest {
    private val sent = mutableListOf<Int>()
    private val cursor = TaoDragCursor { sent += it }

    @Test
    fun `leaving the handle mid-drag keeps the resize cursor until release`() {
        cursor.setIcon(TaoPointerIcons.ResizeEastWest)
        cursor.onPrimaryButton(true)
        cursor.setIcon(PointerIcon.Default)
        cursor.setIcon(PointerIcon.Text)
        assertEquals(listOf(TaoCursorIcon.EW_RESIZE), sent)

        cursor.onPrimaryButton(false)
        assertEquals(listOf(TaoCursorIcon.EW_RESIZE, TaoCursorIcon.TEXT), sent)
    }

    @Test
    fun `releasing over the handle sends nothing and hover resumes`() {
        cursor.setIcon(TaoPointerIcons.ResizeNorthSouth)
        cursor.onPrimaryButton(true)
        cursor.setIcon(PointerIcon.Text)
        cursor.setIcon(TaoPointerIcons.ResizeNorthSouth)
        cursor.onPrimaryButton(false)
        assertEquals(listOf(TaoCursorIcon.NS_RESIZE), sent)

        cursor.setIcon(PointerIcon.Default)
        assertEquals(listOf(TaoCursorIcon.NS_RESIZE, TaoCursorIcon.DEFAULT), sent)
    }

    @Test
    fun `an ordinary click or focus loss sends nothing`() {
        cursor.onPrimaryButton(true)
        cursor.onPrimaryButton(false)
        cursor.cancel()
        assertEquals(emptyList(), sent)

        cursor.setIcon(PointerIcon.Text)
        cursor.onPrimaryButton(true)
        cursor.onPrimaryButton(false)
        cursor.cancel()
        assertEquals(listOf(TaoCursorIcon.TEXT), sent)
    }

    @Test
    fun `hover icons pass through unfiltered, repeats included`() {
        // The resize frame sets the native cursor on its own, so a repeat is not necessarily redundant.
        cursor.setIcon(PointerIcon.Hand)
        cursor.setIcon(PointerIcon.Hand)
        assertEquals(listOf(TaoCursorIcon.HAND, TaoCursorIcon.HAND), sent)
    }

    @Test
    fun `focus loss mid-drag applies the hovered icon and the late release sends nothing`() {
        cursor.setIcon(TaoPointerIcons.ResizeEastWest)
        cursor.onPrimaryButton(true)
        cursor.setIcon(PointerIcon.Text)
        cursor.cancel()
        assertEquals(listOf(TaoCursorIcon.EW_RESIZE, TaoCursorIcon.TEXT), sent)

        cursor.setIcon(PointerIcon.Hand)
        cursor.onPrimaryButton(false)
        assertEquals(listOf(TaoCursorIcon.EW_RESIZE, TaoCursorIcon.TEXT, TaoCursorIcon.HAND), sent)
    }

    @Test
    fun `a press after a lost release starts from the current hover`() {
        cursor.setIcon(TaoPointerIcons.ResizeEastWest)
        cursor.onPrimaryButton(true)
        cursor.setIcon(PointerIcon.Text)
        cursor.onPrimaryButton(true)
        cursor.setIcon(PointerIcon.Hand)
        assertEquals(listOf(TaoCursorIcon.EW_RESIZE, TaoCursorIcon.TEXT, TaoCursorIcon.HAND), sent)
    }

    @Test
    fun `a drag started elsewhere does not hold a resize cursor it crosses`() {
        cursor.setIcon(PointerIcon.Text)
        cursor.onPrimaryButton(true)
        cursor.setIcon(TaoPointerIcons.ResizeEastWest)
        cursor.setIcon(PointerIcon.Default)
        assertEquals(listOf(TaoCursorIcon.TEXT, TaoCursorIcon.EW_RESIZE, TaoCursorIcon.DEFAULT), sent)
    }

    @Test
    fun `a drag from a non-resize icon follows the hover`() {
        cursor.setIcon(TaoPointerIcons.Grab)
        cursor.onPrimaryButton(true)
        cursor.setIcon(TaoPointerIcons.Grabbing)
        assertEquals(listOf(TaoCursorIcon.GRAB, TaoCursorIcon.GRABBING), sent)
    }

    @Test
    fun `an AWT-backed resize icon is held as well`() {
        cursor.setIcon(PointerIcon(Cursor(Cursor.E_RESIZE_CURSOR)))
        cursor.onPrimaryButton(true)
        cursor.setIcon(PointerIcon.Text)
        assertEquals(listOf(TaoCursorIcon.EW_RESIZE), sent)
    }

    @Test
    fun `a move with the button already up ends the hold`() {
        cursor.setIcon(TaoPointerIcons.ResizeEastWest)
        cursor.onPrimaryButton(true)
        cursor.setIcon(PointerIcon.Text)
        cursor.onMove { true }
        assertEquals(listOf(TaoCursorIcon.EW_RESIZE), sent)

        cursor.onMove { false }
        cursor.setIcon(PointerIcon.Hand)
        assertEquals(listOf(TaoCursorIcon.EW_RESIZE, TaoCursorIcon.TEXT, TaoCursorIcon.HAND), sent)
    }

    @Test
    fun `the button state is only queried during a hold`() {
        var queries = 0
        val isDown = {
            queries++
            true
        }
        cursor.setIcon(TaoPointerIcons.ResizeEastWest)
        cursor.onMove(isDown)
        assertEquals(0, queries)

        cursor.onPrimaryButton(true)
        cursor.onMove(isDown)
        assertEquals(1, queries)

        cursor.onPrimaryButton(false)
        cursor.onMove(isDown)
        assertEquals(1, queries)
    }

    @Test
    fun `a popup closing mid-drag does not reset the held cursor`() {
        val popup = cursor.newSharing()
        cursor.setIcon(TaoPointerIcons.ResizeEastWest)
        cursor.onPrimaryButton(true)
        cursor.setIcon(PointerIcon.Text)
        popup.setIcon(PointerIcon.Hand)
        popup.close()
        assertEquals(listOf(TaoCursorIcon.EW_RESIZE), sent)

        // The owner's own hover comes back, not the popup's icon.
        cursor.onPrimaryButton(false)
        assertEquals(listOf(TaoCursorIcon.EW_RESIZE, TaoCursorIcon.TEXT), sent)
    }

    @Test
    fun `a popup icon passes through without a hold and is not taken for the owner's hover`() {
        cursor.newSharing().setIcon(TaoPointerIcons.ResizeEastWest)
        cursor.onPrimaryButton(true)
        cursor.setIcon(PointerIcon.Text)
        assertEquals(listOf(TaoCursorIcon.EW_RESIZE, TaoCursorIcon.TEXT), sent)
    }

    @Test
    fun `a popup's hold survives another popup closing and hover changes elsewhere`() {
        val dragged = cursor.newSharing()
        val other = cursor.newSharing()
        dragged.setIcon(TaoPointerIcons.ResizeEastWest)
        dragged.onPrimaryButton(true)
        other.setIcon(PointerIcon.Hand)
        other.onPrimaryButton(false)
        other.close()
        cursor.setIcon(PointerIcon.Crosshair)
        cursor.onPrimaryButton(false)
        dragged.setIcon(PointerIcon.Text)
        assertEquals(listOf(TaoCursorIcon.EW_RESIZE), sent)

        dragged.onPrimaryButton(false)
        cursor.setIcon(PointerIcon.Hand)
        assertEquals(listOf(TaoCursorIcon.EW_RESIZE, TaoCursorIcon.TEXT, TaoCursorIcon.HAND), sent)
    }

    @Test
    fun `closing the popup being dragged restores the arrow and frees the cursor`() {
        val popup = cursor.newSharing()
        popup.setIcon(TaoPointerIcons.ResizeEastWest)
        popup.onPrimaryButton(true)
        popup.close()
        cursor.setIcon(PointerIcon.Text)
        assertEquals(listOf(TaoCursorIcon.EW_RESIZE, TaoCursorIcon.DEFAULT, TaoCursorIcon.TEXT), sent)
    }

    @Test
    fun `closing an idle popup restores the arrow`() {
        val popup = cursor.newSharing()
        popup.setIcon(PointerIcon.Text)
        popup.close()
        assertEquals(listOf(TaoCursorIcon.TEXT, TaoCursorIcon.DEFAULT), sent)
    }

    @Test
    fun `the owner losing focus ends a popup's hold on the popup's hover`() {
        val popup = cursor.newSharing()
        popup.setIcon(TaoPointerIcons.ResizeEastWest)
        popup.onPrimaryButton(true)
        popup.setIcon(PointerIcon.Text)
        cursor.cancel()
        cursor.setIcon(PointerIcon.Hand)
        assertEquals(listOf(TaoCursorIcon.EW_RESIZE, TaoCursorIcon.TEXT, TaoCursorIcon.HAND), sent)
    }

    @Test
    fun `a press in another scene takes over a hold that lost its release`() {
        val popup = cursor.newSharing()
        popup.setIcon(TaoPointerIcons.ResizeEastWest)
        popup.onPrimaryButton(true)
        cursor.setIcon(TaoPointerIcons.ResizeNorthSouth)
        cursor.onPrimaryButton(true)
        popup.onPrimaryButton(false)
        popup.close()
        assertEquals(listOf(TaoCursorIcon.EW_RESIZE, TaoCursorIcon.NS_RESIZE), sent)

        cursor.setIcon(PointerIcon.Text)
        cursor.onPrimaryButton(false)
        assertEquals(listOf(TaoCursorIcon.EW_RESIZE, TaoCursorIcon.NS_RESIZE, TaoCursorIcon.TEXT), sent)
    }
}
