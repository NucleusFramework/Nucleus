package dev.nucleusframework.window.tao.ffi

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.graalvm.annotations.NativeImageAccess

/**
 * JNI bridge to the macOS NSDraggingDestination / NSDraggingSource helper for
 * the Tao backend (`macos/dnd.m`, shipped as `libnucleus_tao_dnd.dylib`).
 *
 * Mirrors [NativeTaoWindowsDndBridge]: same callback shape, same drop-effect
 * constants. The first parameter of every callback is the NSView pointer (not
 * an HWND) — opaque Long passed through unchanged for diagnostic purposes.
 *
 * Lifecycle: [nativeRegister] from the Tao event-loop thread (= macOS main
 * thread = Compose dispatcher thread) once the NSView is realised;
 * [nativeRevoke] before the window is destroyed. The native side holds a
 * GlobalRef on the callback object until revoke is called.
 */
@NativeImageAccess(jni = true)
internal object NativeTaoMacOsDndBridge {
    private const val LIBRARY_NAME = "nucleus_tao_dnd"

    private val loaded = NativeLibraryLoader.load(LIBRARY_NAME, NativeTaoMacOsDndBridge::class.java)

    val isLoaded: Boolean get() = loaded

    /**
     * Receives raw NSDraggingDestination callbacks. All callbacks fire on the
     * macOS main thread. [x]/[y] are in physical pixels, top-left origin
     * (already converted from the NSView's coordinate system).
     *
     * Return values for `onDragEnter`/`onDragOver`/`onDrop`:
     *   - [DROP_EFFECT_NONE] — reject the drag/drop
     *   - [DROP_EFFECT_COPY] — accept as a copy
     */
    interface Callback {
        /**
         * Updates the hover preview for this drag (read in `draggingEntered:`,
         * before the first `onDragEnter`); all `null` clears it.
         */
        @NativeImageAccess(jni = true)
        fun onDragData(
            nsView: Long,
            files: Array<String>?,
            text: String?,
            uris: Array<String>?,
        )

        @Suppress("FunctionParameterNaming")
        @NativeImageAccess(jni = true)
        fun onDragEnter(
            nsView: Long,
            x: Int,
            y: Int,
            modState: Int,
            hasData: Boolean,
        ): Int

        @Suppress("FunctionParameterNaming")
        @NativeImageAccess(jni = true)
        fun onDragOver(
            nsView: Long,
            x: Int,
            y: Int,
            modState: Int,
            hasData: Boolean,
        ): Int

        @NativeImageAccess(jni = true)
        fun onDragLeave(nsView: Long)

        @Suppress("FunctionParameterNaming")
        @NativeImageAccess(jni = true)
        fun onDrop(
            nsView: Long,
            x: Int,
            y: Int,
            modState: Int,
            files: Array<String>?,
            text: String?,
            uris: Array<String>?,
        ): Int
    }

    @JvmStatic
    external fun nativeRegister(
        nsView: Long,
        callback: Callback,
    ): Int

    @JvmStatic
    external fun nativeRevoke(nsView: Long): Int

    /**
     * Keeps the host alive while an outbound drag session owns the main thread.
     *
     * [pump] is upcalled ~120×/s off a run-loop timer that [nativeStartDrag]
     * schedules for the session's lifetime, on the macOS main thread (= Tao
     * event-loop thread). Implementations must drain the main dispatcher and
     * schedule a frame — and must not block, since AppKit's drag tracking is
     * waiting on the return.
     *
     * Must be a named class, not a lambda or anonymous object: GraalVM's
     * `GetMethodID` does not pick up inherited interface methods on anonymous
     * classes (same constraint as [Callback]).
     */
    interface DragPump {
        @NativeImageAccess(jni = true)
        fun pump()
    }

    /**
     * Starts an outbound OS drag session via
     * `[NSView beginDraggingSessionWithItems:event:source:]`.
     *
     * Synchronous: the native side pumps the AppKit run loop until the user
     * drops or cancels, then returns the negotiated drop effect. Must run on
     * the macOS main thread (= Tao event-loop thread).
     *
     * Either [files] or [text] (or both) must be non-null/non-empty.
     *
     * @param allowedEffects bitmask of [DROP_EFFECT_COPY] / [DROP_EFFECT_MOVE] /
     *   [DROP_EFFECT_LINK]
     * @param iconArgb the drag image as premultiplied ARGB (`0xAARRGGBB`)
     *   device pixels, row-major, `iconWidth × iconHeight`; `null` for the
     *   platform default (the file's Finder icon, nothing for text).
     *   [iconScale] is the device pixels per point it was rendered at,
     *   [iconHotX] / [iconHotY] the pointer's position inside it in device
     *   pixels. The image is anchored there, at the drag's mouse-down point.
     * @param pump invoked repeatedly during the drag so the suppressed Tao tick
     *   can still drain and render; see [DragPump]. `null` disables it.
     * @return one of [DROP_EFFECT_NONE]/[DROP_EFFECT_COPY]/[DROP_EFFECT_MOVE]/[DROP_EFFECT_LINK]
     */
    @Suppress("LongParameterList")
    @JvmStatic
    external fun nativeStartDrag(
        nsView: Long,
        files: Array<String>?,
        text: String?,
        allowedEffects: Int,
        iconArgb: IntArray?,
        iconWidth: Int,
        iconHeight: Int,
        iconScale: Float,
        iconHotX: Int,
        iconHotY: Int,
        pump: DragPump?,
    ): Int

    const val DROP_EFFECT_NONE: Int = 0
    const val DROP_EFFECT_COPY: Int = 1
    const val DROP_EFFECT_MOVE: Int = 2
    const val DROP_EFFECT_LINK: Int = 4
}
