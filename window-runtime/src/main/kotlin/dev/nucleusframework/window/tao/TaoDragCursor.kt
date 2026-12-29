package dev.nucleusframework.window.tao

import androidx.compose.ui.input.pointer.PointerIcon
import dev.nucleusframework.window.tao.event.toTaoCursorIconCode

/**
 * Keeps a resize cursor across hover-target changes during a primary-button drag.
 *
 * Dragging a splitter moves the pointer off the handle faster than the layout follows,
 * so Compose reports the icon of whatever is under the pointer (text, arrow) and the
 * cursor flickers. A press made while a resize cursor is requested holds that cursor
 * until the button is released or the drag is abandoned ([cancel]); icons requested
 * meanwhile are remembered and the last one is applied when the hold ends.
 *
 * Without a hold every requested icon goes straight to [setNativeCursor], and button or
 * focus changes send nothing. Main thread only, one instance per native surface.
 */
internal class TaoDragCursor(
    private val setNativeCursor: (Int) -> Unit,
) {
    private var hoverCode = TaoCursorIcon.DEFAULT
    private var heldCode: Int? = null

    /** The icon Compose wants for the current hover target. */
    fun setIcon(icon: PointerIcon) {
        hoverCode = icon.toTaoCursorIconCode()
        if (heldCode == null) setNativeCursor(hoverCode)
    }

    /** Call before the scene gets the event: a press reads the icon hovered at that moment. */
    fun onPrimaryButton(pressed: Boolean) {
        // Also on a press: the previous release may never have reached us.
        cancel()
        if (pressed) heldCode = hoverCode.takeIf { it in RESIZE_CODES }
    }

    /**
     * For a surface that does not capture the mouse, so a release outside it is never
     * reported: ends the hold once [isPrimaryDown] says the button is up. The platform is
     * only asked during a hold, never on ordinary hover.
     */
    fun onMove(isPrimaryDown: () -> Boolean) {
        if (heldCode != null && !isPrimaryDown()) cancel()
    }

    /**
     * A write by another scene sharing this native cursor (a popup layer). Dropped during a
     * hold, and never taken for this scene's own hover icon.
     */
    fun setForeignCode(code: Int) {
        if (heldCode == null) setNativeCursor(code)
    }

    /** Ends a hold whose release may never arrive, e.g. on focus loss. No-op without one. */
    fun cancel() {
        val held = heldCode ?: return
        heldCode = null
        if (hoverCode != held) setNativeCursor(hoverCode)
    }

    private companion object {
        val RESIZE_CODES =
            setOf(
                TaoCursorIcon.EW_RESIZE,
                TaoCursorIcon.NS_RESIZE,
                TaoCursorIcon.NESW_RESIZE,
                TaoCursorIcon.NWSE_RESIZE,
            )
    }
}
