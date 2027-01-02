package dev.nucleusframework.window.tao.scene

import androidx.compose.ui.unit.IntSize
import java.util.concurrent.ConcurrentHashMap

/**
 * Size of the last frame each window's host presented, keyed by
 * `TaoWindow.handle` — the seam the headful suite asserts the #576 contract
 * through: a resize event must not end its run-loop turn before a frame at
 * the new size has been presented, or the compositor (Core Animation on
 * macOS, DWM on Windows) shows the previous frame stretched to the new
 * bounds and the whole content trembles.
 *
 * The macOS (Metal) and Windows (ANGLE) hosts record; the Linux host leaves
 * its entries `null`.
 * Same shape as [dev.nucleusframework.window.tao.popup.TaoPopupDiagnostics]:
 * plain writes on the frame path, not snapshot state.
 */
internal object TaoPresentDiagnostics {
    private val last = ConcurrentHashMap<Long, IntSize>()
    private val counts = ConcurrentHashMap<Long, Int>()
    private val resizes = ConcurrentHashMap<Long, List<IntSize>>()

    fun record(
        windowHandle: Long,
        sizePx: IntSize,
    ) {
        if (last.put(windowHandle, sizePx) != sizePx) {
            resizes.merge(windowHandle, listOf(sizePx)) { sizes, new -> (sizes + new).takeLast(MAX_RESIZES) }
        }
        counts.merge(windowHandle, 1, Int::plus)
    }

    /** Frames presented for [windowHandle] so far (Windows and macOS hosts). */
    fun presentCount(windowHandle: Long): Int = counts[windowHandle] ?: 0

    /** Physical size of the last frame presented for [windowHandle], `null` before the first. */
    fun lastPresentedPx(windowHandle: Long): IntSize? = last[windowHandle]

    /**
     * The sizes [windowHandle]'s frames went through, oldest first, the last
     * [MAX_RESIZES] of them: whether a resize step got a frame stays readable
     * once a later step has been presented.
     */
    fun presentedSizesPx(windowHandle: Long): List<IntSize> = resizes[windowHandle].orEmpty()

    private const val MAX_RESIZES = 128

    private val mirrored = ConcurrentHashMap<Long, Boolean>()

    /** Records whether [windowHandle]'s host held a frame mirror after its last present (Windows). */
    fun recordMirror(
        windowHandle: Long,
        allocated: Boolean,
    ) {
        mirrored[windowHandle] = allocated
    }

    /** Whether a frame mirror was allocated after [windowHandle]'s last present (Windows; `false` elsewhere). */
    fun hasMirror(windowHandle: Long): Boolean = mirrored[windowHandle] == true
}
