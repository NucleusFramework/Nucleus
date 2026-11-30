package dev.nucleusframework.webview.windows

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.BaseTSD
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions

/** The few Win32 calls the WebView2 torture needs, from the test JVM only (JNA). */
internal object Win32 {
    private interface K32 : StdCallLibrary {
        fun GetCurrentProcess(): WinNT.HANDLE

        fun GetProcessHandleCount(
            process: WinNT.HANDLE,
            count: IntArray,
        ): Boolean
    }

    private interface U32 : StdCallLibrary {
        fun GetGuiResources(
            process: WinNT.HANDLE,
            flags: Int,
        ): Int

        fun SendMessageW(
            hwnd: WinDef.HWND,
            msg: Int,
            wParam: BaseTSD.LONG_PTR,
            lParam: BaseTSD.LONG_PTR,
        ): BaseTSD.LONG_PTR

        fun PostMessageW(
            hwnd: WinDef.HWND,
            msg: Int,
            wParam: BaseTSD.LONG_PTR,
            lParam: BaseTSD.LONG_PTR,
        ): Boolean

        fun GetWindowLongPtrW(
            hwnd: WinDef.HWND,
            index: Int,
        ): Pointer?

        fun SetWindowLongPtrW(
            hwnd: WinDef.HWND,
            index: Int,
            value: Pointer?,
        ): Pointer?

        fun CallWindowProcW(
            prev: Pointer?,
            hwnd: WinDef.HWND,
            msg: Int,
            wParam: WinDef.WPARAM,
            lParam: WinDef.LPARAM,
        ): WinDef.LRESULT
    }

    private val k32: K32 = Native.load("kernel32", K32::class.java, W32APIOptions.DEFAULT_OPTIONS)
    private val u32: U32 = Native.load("user32", U32::class.java, W32APIOptions.DEFAULT_OPTIONS)

    const val WM_LBUTTONDOWN = 0x0201
    const val WM_LBUTTONUP = 0x0202
    const val WM_MOUSEMOVE = 0x0200
    const val MK_LBUTTON = 0x0001
    const val GWLP_WNDPROC = -4

    fun hwnd(handle: Long): WinDef.HWND = WinDef.HWND(Pointer(handle))

    fun handleCount(): Int {
        val out = IntArray(1)
        k32.GetProcessHandleCount(k32.GetCurrentProcess(), out)
        return out[0]
    }

    /** GDI objects (flags 0) and USER objects (flags 1) of this process. */
    fun gdiObjects(): Int = u32.GetGuiResources(k32.GetCurrentProcess(), 0)

    fun userObjects(): Int = u32.GetGuiResources(k32.GetCurrentProcess(), 1)

    private fun lParam(
        x: Int,
        y: Int,
    ): Long = ((y.toLong() and 0xFFFF) shl 16) or (x.toLong() and 0xFFFF)

    /**
     * A left click at client coordinates, posted like real input: a cross-thread SendMessage
     * would run the window's handler inside an input-synchronous call, which real input never
     * does (COM refuses outgoing calls there).
     */
    fun click(
        hwnd: Long,
        x: Int,
        y: Int,
    ) {
        val h = hwnd(hwnd)
        val l = BaseTSD.LONG_PTR(lParam(x, y))
        u32.PostMessageW(h, WM_MOUSEMOVE, BaseTSD.LONG_PTR(0), l)
        u32.PostMessageW(h, WM_LBUTTONDOWN, BaseTSD.LONG_PTR(MK_LBUTTON.toLong()), l)
        u32.PostMessageW(h, WM_LBUTTONUP, BaseTSD.LONG_PTR(0), l)
    }

    fun wndProc(hwnd: Long): Pointer? = u32.GetWindowLongPtrW(hwnd(hwnd), GWLP_WNDPROC)

    fun setWndProc(
        hwnd: Long,
        proc: Pointer?,
    ): Pointer? = u32.SetWindowLongPtrW(hwnd(hwnd), GWLP_WNDPROC, proc)

    /** A third-party `SetWindowLongPtr` subclass that counts messages and forwards them. */
    class ForeignSubclass(
        private val hwnd: Long,
    ) {
        @Volatile var messages: Int = 0
        private var previous: Pointer? = null

        // Held strongly: JNA callbacks are collected with their object.
        private val proc =
            object : com.sun.jna.platform.win32.WinUser.WindowProc {
                override fun callback(
                    h: WinDef.HWND,
                    msg: Int,
                    w: WinDef.WPARAM,
                    l: WinDef.LPARAM,
                ): WinDef.LRESULT {
                    messages++
                    return u32.CallWindowProcW(previous, h, msg, w, l)
                }
            }

        fun install() {
            previous =
                u32.SetWindowLongPtrW(
                    hwnd(hwnd),
                    GWLP_WNDPROC,
                    com.sun.jna.CallbackReference
                        .getFunctionPointer(proc),
                )
        }

        fun uninstall() {
            u32.SetWindowLongPtrW(hwnd(hwnd), GWLP_WNDPROC, previous)
        }
    }

    /** `msedgewebview2.exe` processes that descend from this JVM. */
    fun webViewProcesses(): Int =
        ProcessHandle
            .current()
            .descendants()
            .filter {
                it
                    .info()
                    .command()
                    .orElse("")
                    .endsWith("msedgewebview2.exe", ignoreCase = true)
            }.count()
            .toInt()
}
