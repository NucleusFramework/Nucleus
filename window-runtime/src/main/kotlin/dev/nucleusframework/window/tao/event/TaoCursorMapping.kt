package dev.nucleusframework.window.tao.event

import androidx.compose.ui.input.pointer.PointerIcon
import dev.nucleusframework.window.tao.TaoCursorIcon
import dev.nucleusframework.window.tao.TaoPointerIcon
import java.awt.Cursor
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level
import java.util.logging.Logger

private val cursorLogger: Logger = Logger.getLogger("dev.nucleusframework.window.tao.cursor")
private val warnedCursorTypes: MutableSet<Class<*>> = ConcurrentHashMap.newKeySet()

/**
 * Maps a Compose [PointerIcon] to the wire-format integer code consumed
 * by `NativeTaoBridge.nativeSetCursorIcon`.
 *
 * The four well-known singletons (`Default`, `Text`, `Hand`, `Crosshair`)
 * are matched by reference. Anything else is unwrapped via reflection
 * because Compose's `PointerIcon` doesn't expose its underlying AWT
 * cursor as a public API — every Tao host previously inlined this same
 * trick.
 */
internal fun PointerIcon.toTaoCursorIconCode(): Int {
    // Nucleus' own icons ([TaoPointerIcons]) carry the native code directly;
    // everything else is a Compose singleton or an AWT-backed cursor.
    if (this is TaoPointerIcon) return code
    when (this) {
        PointerIcon.Default -> return TaoCursorIcon.DEFAULT
        PointerIcon.Text -> return TaoCursorIcon.TEXT
        PointerIcon.Hand -> return TaoCursorIcon.HAND
        PointerIcon.Crosshair -> return TaoCursorIcon.CROSSHAIR
    }
    return runCatching {
        val cursor = javaClass.getMethod("getCursor").invoke(this) as? Cursor
        when (cursor?.type) {
            Cursor.TEXT_CURSOR -> TaoCursorIcon.TEXT
            Cursor.HAND_CURSOR -> TaoCursorIcon.HAND
            Cursor.CROSSHAIR_CURSOR -> TaoCursorIcon.CROSSHAIR
            Cursor.WAIT_CURSOR -> TaoCursorIcon.WAIT
            Cursor.MOVE_CURSOR -> TaoCursorIcon.MOVE
            Cursor.E_RESIZE_CURSOR, Cursor.W_RESIZE_CURSOR -> TaoCursorIcon.EW_RESIZE
            Cursor.N_RESIZE_CURSOR, Cursor.S_RESIZE_CURSOR -> TaoCursorIcon.NS_RESIZE
            Cursor.NE_RESIZE_CURSOR, Cursor.SW_RESIZE_CURSOR -> TaoCursorIcon.NESW_RESIZE
            Cursor.NW_RESIZE_CURSOR, Cursor.SE_RESIZE_CURSOR -> TaoCursorIcon.NWSE_RESIZE
            else -> TaoCursorIcon.DEFAULT
        }
    }.onFailure { error ->
        if (warnedCursorTypes.add(javaClass)) {
            cursorLogger.log(
                Level.WARNING,
                "Failed to unwrap PointerIcon of type ${javaClass.name} via getCursor(); " +
                    "falling back to the default cursor. Under ProGuard/R8, keep " +
                    "androidx.compose.ui.input.pointer.AwtCursor#getCursor() or use TaoPointerIcons.",
                error,
            )
        }
    }.getOrDefault(TaoCursorIcon.DEFAULT)
}
