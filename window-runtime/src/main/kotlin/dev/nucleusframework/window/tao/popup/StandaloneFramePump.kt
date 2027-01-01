package dev.nucleusframework.window.tao.popup

import dev.nucleusframework.window.tao.dispatch.TaoMainDispatcher
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Coalesced on-demand frames for a standalone popup. Every scene
 * `requestFrame` (scroll, pointer, animation) goes through [schedule] —
 * there is no separate wheel paint path.
 *
 * [render] is always posted, never run from inside [schedule]: the caller may
 * be anywhere on the Tao main thread, including inside a layout pass.
 *  - Of this popup: a scrollbar drag measures synchronously inside the pointer
 *    event, and a `LaunchedEffect` started there dispatches into the scene
 *    dispatcher, which schedules a frame. Compose throws
 *    `performMeasureAndLayout called during measure layout` if it runs inline.
 *  - Of another window (#1097): Compose registers a snapshot apply pump on each
 *    scene's dispatcher, so any state write in the process dispatches here. An
 *    inline frame would apply the global snapshot in the middle of that
 *    window's layout, once per write, and freeze the event loop.
 */
internal class StandaloneFramePump(
    private val post: (Runnable) -> Unit = { block ->
        TaoMainDispatcher.dispatch(EmptyCoroutineContext, block)
    },
    private val render: () -> Unit,
) {
    private val pending = AtomicBoolean(false)

    @Volatile
    var disposed: Boolean = false

    fun schedule() {
        if (disposed) return
        if (!pending.compareAndSet(false, true)) return
        post(Runnable { runRender() })
    }

    private fun runRender() {
        pending.set(false)
        if (disposed) return
        render()
    }
}
