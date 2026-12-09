package dev.nucleusframework.window.tao.ffi

import dev.nucleusframework.core.runtime.NativeLibraryLoader
import dev.nucleusframework.graalvm.annotations.NativeImageAccess

private const val LIBRARY_NAME = "nucleus_tao_windows_native_view"

/**
 * JNI bridge for the Windows NativeView subview path. Reparents a
 * user-supplied child HWND under the Tao main HWND, sizes it via
 * `SetWindowPos`, and clips it via `SetWindowRgn(CreateRoundRectRgn)`
 * for rounded corners.
 *
 * Mirrors macOS `NativeTaoMacOsNativeViewBridge`, but operates on
 * HWNDs instead of NSViews. All entry points must run on the Tao
 * main UI thread (= the thread that owns the parent HWND).
 */
@Suppress("TooManyFunctions")
@NativeImageAccess(jni = true)
internal object NativeTaoWindowsNativeViewBridge {
    val isLoaded: Boolean = NativeLibraryLoader.load(LIBRARY_NAME, NativeTaoWindowsNativeViewBridge::class.java)

    @JvmStatic
    external fun nativeAttach(
        parentHwnd: Long,
        childHwnd: Long,
    )

    @JvmStatic
    external fun nativeDetach(childHwnd: Long)

    @JvmStatic
    external fun nativeSetFrame(
        parentHwnd: Long,
        childHwnd: Long,
        xPx: Int,
        yPx: Int,
        widthPx: Int,
        heightPx: Int,
    )

    /**
     * Clips [childHwnd] with a rounded-rect region. [radiusPx] is capped
     * natively at `min(w, h) / 2`; pass `Float.POSITIVE_INFINITY` for
     * fully circular.
     */
    @JvmStatic
    external fun nativeSetCornerRadius(
        parentHwnd: Long,
        childHwnd: Long,
        radiusPx: Float,
    )

    /**
     * Returns true if the calling thread's currently-focused HWND is
     * [parentHwnd] itself or any descendant. Used by the Windows
     * `DecoratedWindow` to keep the window visually "active" when
     * keyboard focus moves to an embedded child HWND like WebView2 —
     * Tao reports the main HWND as unfocused (Win32 focus is on the
     * child) but for app purposes the window is still in use.
     */
    @JvmStatic
    external fun nativeIsFocusInTree(parentHwnd: Long): Boolean

    /**
     * Synthesises a mouse message onto [childHwnd] at the parent-client
     * (top-left, physical pixels) coordinate. When [childHwnd] is not a
     * window (WebView2 CompositionController), the message is sent to
     * [parentHwnd] so a parent subclass can forward it.
     * [type]: 1 down, 2 up, 3 move. [button]: 0 none, 1 primary, 2 secondary.
     */
    @JvmStatic
    external fun nativeDispatchPointer(
        parentHwnd: Long,
        childHwnd: Long,
        type: Int,
        xPx: Float,
        yPx: Float,
        button: Int,
        pressed: Boolean,
    )

    /** Forwards a Compose scroll delta as `WM_MOUSEWHEEL` / `WM_MOUSEHWHEEL`. */
    @JvmStatic
    external fun nativeDispatchScroll(
        parentHwnd: Long,
        childHwnd: Long,
        xPx: Float,
        yPx: Float,
        dx: Float,
        dy: Float,
    )

    /**
     * Hands Win32 keyboard focus back to [parentHwnd] when a descendant (an
     * embedded child) holds it, and returns whether it did. Called after a
     * press Compose kept, so the keyboard follows the click.
     */
    @JvmStatic
    external fun nativeClaimKeyboardForCompose(parentHwnd: Long): Boolean

    /**
     * The mouse buttons this thread's queue holds down, as a mask: bit 0
     * left, bit 1 right, bit 2 middle. The truth behind a release a child
     * HWND captured and Compose never saw.
     */
    @JvmStatic
    external fun nativeQueryPointerButtons(): Int

    /**
     * Takes the mouse capture back from an embedded child of [parentHwnd],
     * and returns whether it had one. A child that captures on a forwarded
     * press would otherwise keep every later mouse message, leaving the whole
     * Compose window unable to see the pointer.
     */
    @JvmStatic
    external fun nativeReleaseChildCapture(parentHwnd: Long): Boolean

    /**
     * The pointer's position in [parentHwnd]'s client pixels, packed as
     * `(x shl 32) or (y and 0xffffffff)`, or [Long.MIN_VALUE] when it cannot
     * be read. Tao reports a button without one, and the move that would
     * have carried it may never have reached the window.
     */
    @JvmStatic
    external fun nativeCursorPosInClient(parentHwnd: Long): Long

    // ── Diagnostics for the headful suite ─────────────────────────────

    /**
     * A single-line `EDIT` control created as a hidden top-level window,
     * for a headful case to embed through `NativeView` (whose attach
     * turns it into a child of the Tao HWND). 0 on failure. Destroy with
     * [nativeDiagDestroyWindow].
     */
    @JvmStatic
    external fun nativeDiagCreateEdit(): Long

    /** `DestroyWindow` on a control from [nativeDiagCreateEdit]. */
    @JvmStatic
    external fun nativeDiagDestroyWindow(hwnd: Long)

    /**
     * Posts the mouse message [msg] (`WM_LBUTTONDOWN`, `WM_MOUSEWHEEL`, …)
     * with [wParam] at [clientX], [clientY] (client px of [hwnd]; converted to
     * screen px for a wheel message, as Win32 sends it): it then arrives from
     * the queue like real input, through every subclass and Tao's own
     * procedure. False when [hwnd] is not a window.
     */
    @JvmStatic
    external fun nativeDiagPostMouse(
        hwnd: Long,
        msg: Int,
        wParam: Int,
        clientX: Int,
        clientY: Int,
    ): Boolean

    /** The HWND holding Win32 keyboard focus on this thread's queue (`GetFocus`), or 0. */
    @JvmStatic
    external fun nativeDiagFocusedHwnd(): Long

    /** The text of a control from [nativeDiagCreateEdit], or null. */
    @JvmStatic
    external fun nativeDiagWindowText(hwnd: Long): String?

    /** A child's rect in its parent's client px, top-left origin, as `[x, y, w, h]`, or null. */
    @JvmStatic
    external fun nativeDiagWindowFrame(hwnd: Long): IntArray?

    /**
     * The window's client area as DWM holds it (`PrintWindow` with
     * `PW_RENDERFULLCONTENT`, the copy taskbar thumbnails and Alt+Tab draw
     * from), as `[w, h, argb...]` with rows top-down, or null.
     */
    @JvmStatic
    external fun nativeDiagPrintClient(hwnd: Long): IntArray?

    /**
     * The screen in `[x, y, w, h]` physical px as DWM composed it, layered
     * windows included (`BitBlt` with `CAPTUREBLT`), as `[w, h, argb...]`
     * with rows top-down, or null.
     */
    @JvmStatic
    external fun nativeDiagCaptureScreen(
        x: Int,
        y: Int,
        w: Int,
        h: Int,
    ): IntArray?

    /**
     * Injects one step of a pen stroke at [clientX], [clientY] (client px of
     * [hwnd]) through a synthetic `PT_PEN` pointer device — real
     * `WM_POINTER*` messages, hit-tested by the system (#827). [action] is
     * 0 hover, 1 down, 2 drag, 3 up, 4 leave; [eraser] puts the eraser end
     * down. False when injection is disabled (`NUCLEUS_TAO_INPUT_INJECTION`
     * unset), unsupported (before Windows 10 1809) or refused.
     */
    @JvmStatic
    external fun nativeDiagInjectPen(
        hwnd: Long,
        action: Int,
        eraser: Boolean,
        clientX: Int,
        clientY: Int,
    ): Boolean
}
