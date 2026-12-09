package dev.nucleusframework.youtube.torture

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.BaseTSD
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions

/** The few Win32 calls the YouTube torture needs, from the test JVM only (JNA). */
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

        fun PostMessageW(
            hwnd: WinDef.HWND,
            msg: Int,
            wParam: BaseTSD.LONG_PTR,
            lParam: BaseTSD.LONG_PTR,
        ): Boolean

        fun ClientToScreen(
            hwnd: WinDef.HWND,
            point: WinDef.POINT,
        ): Boolean

        fun GetCursorPos(point: WinDef.POINT): Boolean

        fun SetCursorPos(
            x: Int,
            y: Int,
        ): Boolean

        fun mouse_event(
            flags: Int,
            dx: Int,
            dy: Int,
            data: Int,
            extra: BaseTSD.ULONG_PTR,
        )
    }

    private val k32: K32 by lazy { Native.load("kernel32", K32::class.java, W32APIOptions.DEFAULT_OPTIONS) }
    private val u32: U32 by lazy { Native.load("user32", U32::class.java, W32APIOptions.DEFAULT_OPTIONS) }

    private const val WM_MOUSEMOVE = 0x0200
    private const val WM_LBUTTONDOWN = 0x0201
    private const val WM_LBUTTONUP = 0x0202
    private const val MK_LBUTTON = 0x0001

    fun handleCount(): Int {
        val out = IntArray(1)
        k32.GetProcessHandleCount(k32.GetCurrentProcess(), out)
        return out[0]
    }

    /** GDI objects (flags 0) and USER objects (flags 1) of this process. */
    fun guiObjects(flags: Int): Int = u32.GetGuiResources(k32.GetCurrentProcess(), flags)

    /**
     * A left click at client coordinates, posted like real input (a cross-thread SendMessage runs
     * the handler inside an input-synchronous call, which real input never does).
     */
    fun click(
        hwnd: Long,
        x: Int,
        y: Int,
    ) {
        val h = WinDef.HWND(Pointer(hwnd))
        val l = BaseTSD.LONG_PTR(((y.toLong() and 0xFFFF) shl 16) or (x.toLong() and 0xFFFF))
        u32.PostMessageW(h, WM_MOUSEMOVE, BaseTSD.LONG_PTR(0), l)
        u32.PostMessageW(h, WM_LBUTTONDOWN, BaseTSD.LONG_PTR(MK_LBUTTON.toLong()), l)
        u32.PostMessageW(h, WM_LBUTTONUP, BaseTSD.LONG_PTR(0), l)
    }

    /**
     * A real left click (the system input queue, so the topmost window under the point gets it:
     * the NativeView blending overlay over Compose content drawn above a WebView, the Tao window
     * elsewhere), then the cursor goes back where it was.
     */
    fun realClick(
        hwnd: Long,
        x: Int,
        y: Int,
    ) {
        val saved = WinDef.POINT()
        u32.GetCursorPos(saved)
        val p = WinDef.POINT(x, y)
        u32.ClientToScreen(WinDef.HWND(Pointer(hwnd)), p)
        u32.SetCursorPos(p.x, p.y)
        Thread.sleep(80)
        u32.mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, BaseTSD.ULONG_PTR(0))
        Thread.sleep(40)
        u32.mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, BaseTSD.ULONG_PTR(0))
        Thread.sleep(80)
        u32.SetCursorPos(saved.x, saved.y)
    }

    private const val MOUSEEVENTF_LEFTDOWN = 0x0002
    private const val MOUSEEVENTF_LEFTUP = 0x0004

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
