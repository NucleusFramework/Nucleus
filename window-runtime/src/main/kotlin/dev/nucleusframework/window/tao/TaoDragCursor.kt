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
 * Without a hold every requested icon goes straight to the native cursor, and button or
 * focus changes send nothing.
 *
 * One instance per scene. Scenes drawing on the same native cursor (a macOS window and its
 * popup layers) are created with [newSharing]: each keeps its own hover icon, and a hold by
 * one of them blocks the writes of all. Main thread only.
 */
internal class TaoDragCursor private constructor(
    private val native: NativeCursor,
) {
    constructor(setNativeCursor: (Int) -> Unit) : this(NativeCursor(setNativeCursor))

    private var hoverCode = TaoCursorIcon.DEFAULT

    /** A cursor for another scene on the same native cursor. [close] it with that scene. */
    fun newSharing(): TaoDragCursor = TaoDragCursor(native)

    /** The icon Compose wants for the current hover target. */
    fun setIcon(icon: PointerIcon) {
        hoverCode = icon.toTaoCursorIconCode()
        if (native.holder == null) native.set(hoverCode)
    }

    /** Call before the scene gets the event: a press reads the icon hovered at that moment. */
    fun onPrimaryButton(pressed: Boolean) {
        if (pressed) {
            // There is one primary button: a hold still open here, whoever has it, lost its release.
            endHold(hoverCode)
            if (hoverCode in RESIZE_CODES) {
                native.holder = this
                native.heldCode = hoverCode
            }
        } else if (native.holder === this) {
            endHold(hoverCode)
        }
    }

    /**
     * For a surface that does not capture the mouse, so a release outside it is never
     * reported: ends the hold once [isPrimaryDown] says the button is up. The platform is
     * only asked during a hold, never on ordinary hover.
     */
    fun onMove(isPrimaryDown: () -> Boolean) {
        if (native.holder === this && !isPrimaryDown()) endHold(hoverCode)
    }

    /**
     * Ends a hold whose release may never arrive, e.g. on focus loss, including one by a
     * scene sharing the native cursor. No-op without one.
     */
    fun cancel() {
        native.holder?.let { endHold(it.hoverCode) }
    }

    /** The scene is going away: drops its hold and restores the arrow, unless another scene holds the cursor. */
    fun close() {
        if (native.holder != null && native.holder !== this) return
        native.holder = null
        native.set(TaoCursorIcon.DEFAULT)
    }

    private fun endHold(nextCode: Int) {
        if (native.holder == null) return
        native.holder = null
        if (nextCode != native.heldCode) native.set(nextCode)
    }

    /** The platform cursor and the one hold it can have; [heldCode] is only meaningful with a [holder]. */
    private class NativeCursor(
        val set: (Int) -> Unit,
    ) {
        var holder: TaoDragCursor? = null
        var heldCode = TaoCursorIcon.DEFAULT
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
