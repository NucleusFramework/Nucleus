package dev.nucleusframework.window.tao

import dev.nucleusframework.window.tao.dispatch.TaoMainDispatcher
import dev.nucleusframework.window.tao.ffi.NativeTaoEglBridge

/**
 * Relative pointer subscription opened by [TaoWindow.openRelativePointer].
 * Sample and close it on the Tao event-loop thread. Destroying the window
 * also closes the subscription.
 */
public class TaoRelativePointer internal constructor(
    private val window: TaoWindow,
    private var handle: Long,
) : AutoCloseable {
    private val closeOnDestroy = ::close

    init {
        window.onDestroyed(closeOnDestroy)
    }

    /**
     * Returns a fresh pair of accumulated x and y displacements in logical
     * pixels since subscription, initially zero. Subtract successive samples
     * for the movement since the last read. Throws after [close].
     */
    public fun position(): DoubleArray {
        check(Thread.currentThread() === TaoMainDispatcher.taoMainThread)
        check(handle != 0L) { "Relative pointer is closed" }
        return NativeTaoEglBridge.nativeRelativePointerPosition(handle)
    }

    /** Releases the subscription. Repeated calls have no effect. */
    override fun close() {
        check(Thread.currentThread() === TaoMainDispatcher.taoMainThread)
        if (handle == 0L) return
        window.removeDestroyedListener(closeOnDestroy)
        NativeTaoEglBridge.nativeDestroyRelativePointer(handle)
        handle = 0L
    }
}
