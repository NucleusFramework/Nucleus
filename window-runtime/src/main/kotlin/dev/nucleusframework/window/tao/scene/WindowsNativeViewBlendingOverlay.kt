@file:Suppress("MagicNumber")

package dev.nucleusframework.window.tao.scene

import dev.nucleusframework.graalvm.annotations.NativeImageAccess
import dev.nucleusframework.window.tao.ffi.NativeTaoWindowsOverlayBridge

/**
 * Full-client DirectComposition overlay that composites the host Compose
 * scene over embedded child HWNDs (Win32 children always paint above
 * their parent). [SetWindowRgn][flushRegions] is the union of live
 * NativeView rects: outside it the overlay has no presence, so title bar
 * / regular Compose keep hitting the owner HWND. Inside it the overlay
 * is HTCLIENT and Compose sees the event first.
 *
 * Threading: the Tao Windows event-loop thread.
 */
internal class WindowsNativeViewBlendingOverlay(
    private val host: Host,
) {
    internal interface Host {
        val hwnd: Long
        val widthPx: Int
        val heightPx: Int
        val popupRenderers: MutableMap<Any, () -> Unit>
        var hostContextDirtied: Boolean

        fun requestRedraw()

        /**
         * Subscribes to host-window screen moves. The overlay is a
         * top-level WS_POPUP owned by the host HWND — it does not
         * auto-track the owner, so each move must re-issue the frame.
         */
        fun registerOwnerMoveListener(
            token: Any,
            onMoved: () -> Unit,
        )

        fun unregisterOwnerMoveListener(token: Any)

        /**
         * Renders the host scene into the overlay surface, clipped to
         * [clipRectsPx] (flat x,y,w,h quads, owner-client pixels). The
         * window region already hides everything outside those rects, so
         * clipping skips the redundant raster work — the scene only pays
         * for the pixels the overlay actually shows.
         */
        fun renderBlendingFrame(
            overlayHandle: Long,
            clipRectsPx: FloatArray,
        )

        fun onBlendingPointer(
            type: Int,
            x: Float,
            y: Float,
            button: Int,
            modifiers: Int,
        )

        fun onBlendingScroll(
            x: Float,
            y: Float,
            dx: Float,
            dy: Float,
        )
    }

    private var overlay: Long = 0

    /**
     * The overlay whose frame [Host.renderBlendingFrame] is drawing, 0 between
     * frames. That pass renders the host scene, so it recomposes it too: a
     * NativeView leaving composition there releases the overlay with its frame
     * still on the stack (#901). Its native release waits for the frame, which
     * still flushes into the overlay's surface and presents it.
     */
    private var renderingOverlay: Long = 0
    private var releaseAfterFrame: Boolean = false
    private val rendererToken: Any = Any()
    private val moveListenerToken: Any = Any()
    private var attachCount: Int = 0
    private val rects: MutableMap<Any, IntArray> = LinkedHashMap()
    private val callback = Callback()

    /** Flat x,y,w,h snapshot of [rects], rebuilt by [flushRegions]. */
    private var clipRectsFlat: FloatArray = FloatArray(0)

    val rendererCount: Int get() = if (rendererToken in host.popupRenderers) 1 else 0

    fun retain() {
        if (attachCount == 0) ensureOverlay()
        attachCount++
    }

    fun release() {
        attachCount--
        if (attachCount > 0) return
        attachCount = 0
        destroyOverlay()
    }

    fun setRect(
        token: Any,
        xPx: Int,
        yPx: Int,
        widthPx: Int,
        heightPx: Int,
    ) {
        rects[token] = intArrayOf(xPx, yPx, widthPx, heightPx)
        flushRegions()
    }

    fun removeRect(token: Any) {
        rects.remove(token)
        flushRegions()
    }

    fun syncFrame() {
        val handle = overlay
        if (handle == 0L) return
        NativeTaoWindowsOverlayBridge.nativeSetOverlayFrame(
            handle,
            0,
            0,
            host.widthPx.coerceAtLeast(1),
            host.heightPx.coerceAtLeast(1),
        )
    }

    fun destroyOverlay() {
        releaseSurface()
        rects.clear()
        clipRectsFlat = FloatArray(0)
    }

    /** Keep the registered NativeViews and their regions while replacing the GPU surface. */
    fun releaseGraphics(): () -> Unit {
        releaseSurface()
        return ::rebuildGraphics
    }

    private fun rebuildGraphics() {
        if (attachCount == 0) return

        ensureOverlay()
        check(overlay != 0L) { "Failed to rebuild the NativeView blending overlay" }
    }

    private fun releaseSurface() {
        val handle = overlay
        if (handle == 0L) return
        host.unregisterOwnerMoveListener(moveListenerToken)
        host.popupRenderers.remove(rendererToken)
        NativeTaoWindowsOverlayBridge.nativeSetOverlayCallback(handle, null)
        if (handle == renderingOverlay) {
            releaseAfterFrame = true
        } else {
            NativeTaoWindowsOverlayBridge.nativeReleaseOverlay(handle)
        }
        overlay = 0
        host.hostContextDirtied = true
    }

    private fun ensureOverlay() {
        if (overlay != 0L) return
        if (host.hwnd == 0L || !NativeTaoWindowsOverlayBridge.isLoaded) return
        val created = NativeTaoWindowsOverlayBridge.nativeCreateOverlay(host.hwnd)
        if (created == 0L) return
        overlay = created
        NativeTaoWindowsOverlayBridge.nativeSetOverlayCallback(created, callback)
        NativeTaoWindowsOverlayBridge.nativeSetOverlayFrame(
            created,
            0,
            0,
            host.widthPx.coerceAtLeast(1),
            host.heightPx.coerceAtLeast(1),
        )
        host.popupRenderers[rendererToken] = ::renderFrame
        host.registerOwnerMoveListener(moveListenerToken) { syncFrame() }
        host.hostContextDirtied = true
        flushRegions()
        host.requestRedraw()
    }

    private fun renderFrame() {
        val handle = overlay
        val clip = clipRectsFlat
        // No live NativeView rects → the window region is empty and
        // nothing the overlay could draw is visible; skip the frame.
        if (handle == 0L || clip.isEmpty()) return
        renderingOverlay = handle
        try {
            host.renderBlendingFrame(handle, clip)
        } finally {
            renderingOverlay = 0
            if (releaseAfterFrame) {
                releaseAfterFrame = false
                NativeTaoWindowsOverlayBridge.nativeReleaseOverlay(handle)
            }
        }
    }

    private fun flushRegions() {
        val handle = overlay
        if (handle == 0L) return
        val count = rects.size
        if (count == 0) {
            clipRectsFlat = FloatArray(0)
            NativeTaoWindowsOverlayBridge.nativeSetOverlayRegions(handle, FloatArray(0), 0)
            return
        }
        val flat = FloatArray(count * 4)
        var i = 0
        for (r in rects.values) {
            flat[i] = r[0].toFloat()
            flat[i + 1] = r[1].toFloat()
            flat[i + 2] = r[2].toFloat()
            flat[i + 3] = r[3].toFloat()
            i += 4
        }
        clipRectsFlat = flat
        NativeTaoWindowsOverlayBridge.nativeSetOverlayRegions(handle, flat, count)
    }

    /**
     * Named so GraalVM JNI reachability metadata can register the
     * implementor.
     */
    private inner class Callback : NativeTaoWindowsOverlayBridge.OverlayEventCallback {
        @NativeImageAccess(jni = true)
        override fun onPointerEvent(
            type: Int,
            x: Float,
            y: Float,
            button: Int,
            modifiers: Int,
        ) {
            host.onBlendingPointer(type, x, y, button, modifiers)
        }

        @NativeImageAccess(jni = true)
        override fun onScroll(
            x: Float,
            y: Float,
            dx: Float,
            dy: Float,
        ) {
            host.onBlendingScroll(x, y, dx, dy)
        }
    }
}
