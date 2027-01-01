package dev.nucleusframework.window.tao.headful

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.window.tao.DecoratedWindow
import dev.nucleusframework.window.tao.LocalTaoWindow
import dev.nucleusframework.window.tao.TaoEventCode
import dev.nucleusframework.window.tao.TaoWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The `icon` of a window, read back from the HWND (`WM_GETICON`, then the
 * icon's own bitmap) by another process, as the shell does.
 *
 * It used to reach `ICON_SMALL` only, as a 64 px premultiplied bitmap: Windows
 * takes straight alpha, so translucent pixels came out dark, and it scaled the
 * bitmap down itself. `ICON_BIG`, the taskbar's, was never set.
 */
internal object WindowsIconHeadfulCases {
    fun all(): List<TaoWindowTestCase> = listOf(iconsMatchTheScaleAndFollowTheParameter())

    private fun iconsMatchTheScaleAndFollowTheParameter(): TaoWindowTestCase {
        val icon = mutableStateOf<Painter?>(TwoToneIcon(FIRST))
        val opened = mutableStateOf(true)
        var iconWindow: TaoWindow? = null
        return TaoWindowTestCase(
            name = "windows window icon is drawn at the exact title bar and taskbar sizes",
            skip = { if (Platform.Current != Platform.Windows) "Windows only: WM_GETICON" else null },
            timeoutMillis = TIMEOUT_MILLIS,
            applicationContent = {
                if (opened.value) {
                    DecoratedWindow(
                        onCloseRequest = { opened.value = false },
                        state =
                            WindowState(
                                position = WindowPosition(WINDOW_X_DP.dp, WINDOW_Y_DP.dp),
                                size = DpSize(WINDOW_W_DP.dp, WINDOW_H_DP.dp),
                            ),
                        title = "tao-headful: window icon",
                        icon = icon.value,
                    ) {
                        iconWindow = LocalTaoWindow.current
                    }
                }
            },
        ) {
            awaitUntil("icon window mapped") { iconWindow?.hasRealFramePx() == true }
            settle(SETTLE_MILLIS)
            val target = requireNotNull(iconWindow)
            val scale = target.scaleFactor
            expectIcons("at creation", target, scale, FIRST)

            icon.value = TwoToneIcon(SECOND)
            settle(SETTLE_MILLIS)
            expectIcons("after the icon changed", target, scale, SECOND)

            // Injected where the event loop delivers a monitor change.
            val otherScale = scale + SCALE_STEP
            target.dispatch(TaoEventCode.SCALE_FACTOR_CHANGED, (otherScale * MILLI).roundToInt(), 0)
            settle(SETTLE_MILLIS)
            expectIcons("after a scale change", target, otherScale, SECOND)

            icon.value = null
            settle(SETTLE_MILLIS)
            val cleared = readIcons(target.nativeHandle)
            opened.value = false
            check(cleared.small == null && cleared.big == null) { "icons left after clearing: $cleared" }
        }
    }

    private suspend fun expectIcons(
        step: String,
        window: TaoWindow,
        scale: Float,
        colour: Color,
    ) {
        val icons = readIcons(window.nativeHandle)
        println("[window-icon] $step (scale $scale): $icons")
        expectIcon("$step, ICON_SMALL", icons.small, (SMALL_DP * scale).roundToInt(), colour)
        expectIcon("$step, ICON_BIG", icons.big, (BIG_DP * scale).roundToInt(), colour)
    }

    private fun expectIcon(
        what: String,
        actual: IconPixels?,
        sizePx: Int,
        colour: Color,
    ) {
        checkNotNull(actual) { "$what is not set" }
        check(actual.width == sizePx && actual.height == sizePx) { "$what: expected $sizePx px, got $actual" }
        check(actual.translucent.isCloseTo(colour.copy(alpha = TRANSLUCENT))) { "$what: not straight alpha, $actual" }
        check(actual.opaque.isCloseTo(colour)) { "$what: wrong opaque half, $actual" }
    }

    private fun Color.isCloseTo(other: Color): Boolean =
        abs(red - other.red) <= TOLERANCE &&
            abs(green - other.green) <= TOLERANCE &&
            abs(blue - other.blue) <= TOLERANCE &&
            abs(alpha - other.alpha) <= TOLERANCE

    /** Left half translucent, right half opaque, in one [colour]. */
    private class TwoToneIcon(
        private val colour: Color,
    ) : Painter() {
        override val intrinsicSize: Size = Size.Unspecified

        override fun DrawScope.onDraw() {
            val half = Size(size.width / 2, size.height)
            drawRect(colour.copy(alpha = TRANSLUCENT), size = half)
            drawRect(colour, topLeft = Offset(half.width, 0f), size = half)
        }
    }

    private data class IconPixels(
        val width: Int,
        val height: Int,
        /** Middle of the left half. */
        val translucent: Color,
        /** Middle of the right half. */
        val opaque: Color,
    )

    private data class WindowIcons(
        val small: IconPixels?,
        val big: IconPixels?,
    )

    // Off the Tao thread: WM_GETICON is answered by it.
    private suspend fun readIcons(hwnd: Long): WindowIcons =
        withContext(Dispatchers.IO) {
            val script = READER + "[NucleusIcon]::Dump($hwnd)"
            // Encoded: the Windows command line would strip the script's quotes.
            val encoded =
                Base64
                    .getEncoder()
                    .encodeToString(script.toByteArray(Charsets.UTF_16LE))
            val process =
                ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded)
                    .redirectErrorStream(true)
                    .start()
            // Wait before reading: a blocking read would outlive the case's timeout.
            val exited = process.waitFor(POWERSHELL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!exited) process.destroyForcibly()
            val output = process.inputStream.bufferedReader().readText()
            check(exited && process.exitValue() == 0) { "powershell failed (exited=$exited): $output" }

            fun icon(kind: String): IconPixels? {
                val line = output.lines().firstOrNull { it.startsWith("$kind ") }
                val fields = checkNotNull(line) { "no $kind line in: $output" }.trim().split(' ').drop(1)
                if (fields.first() == "none") return null
                return IconPixels(
                    width = fields[0].toInt(),
                    height = fields[1].toInt(),
                    translucent = Color(fields[2].toLong(HEX)),
                    opaque = Color(fields[3].toLong(HEX)),
                )
            }
            WindowIcons(small = icon("small"), big = icon("big"))
        }

    /** Prints `<kind> <w> <h> <argb left> <argb right>`, or `<kind> none`. */
    private val READER =
        """
        Add-Type -TypeDefinition @'
        using System;
        using System.Runtime.InteropServices;
        public static class NucleusIcon {
            [StructLayout(LayoutKind.Sequential)] struct IconInfo { public bool icon; public int x, y; public IntPtr mask, color; }
            [StructLayout(LayoutKind.Sequential)] struct Bitmap { public int type, w, h, stride; public ushort planes, bpp; public IntPtr bits; }
            [StructLayout(LayoutKind.Sequential)] struct Header {
                public int size, w, h; public ushort planes, bpp; public int compression, imageSize, xppm, yppm, used, important;
            }
            [DllImport("user32.dll")] static extern IntPtr SendMessageTimeoutW(IntPtr h, uint m, IntPtr w, IntPtr l, uint f, uint t, out IntPtr r);
            [DllImport("user32.dll")] static extern bool GetIconInfo(IntPtr icon, out IconInfo info);
            [DllImport("user32.dll")] static extern IntPtr GetDC(IntPtr h);
            [DllImport("gdi32.dll")] static extern int GetObjectW(IntPtr o, int n, out Bitmap b);
            [DllImport("gdi32.dll")] static extern int GetDIBits(IntPtr dc, IntPtr b, uint start, uint lines, int[] bits, ref Header h, uint usage);
            public static void Dump(long hwnd) { Print("small", hwnd, 0); Print("big", hwnd, 1); }
            static void Print(string kind, long hwnd, int which) {
                IntPtr icon;
                if (SendMessageTimeoutW((IntPtr)hwnd, 0x7F, (IntPtr)which, IntPtr.Zero, 2, 5000, out icon) == IntPtr.Zero)
                    throw new Exception("WM_GETICON timed out");
                if (icon == IntPtr.Zero) { Console.WriteLine(kind + " none"); return; }
                IconInfo info; Bitmap b;
                if (!GetIconInfo(icon, out info)) throw new Exception("GetIconInfo failed");
                GetObjectW(info.color, Marshal.SizeOf(typeof(Bitmap)), out b);
                Header h = new Header();
                h.size = Marshal.SizeOf(typeof(Header)); h.w = b.w; h.h = -b.h; h.planes = 1; h.bpp = 32;
                int[] px = new int[b.w * b.h];
                GetDIBits(GetDC(IntPtr.Zero), info.color, 0, (uint)b.h, px, ref h, 0);
                int row = b.h / 2 * b.w;
                Console.WriteLine(kind + " " + b.w + " " + b.h + " " + px[row + b.w / 4].ToString("x8") + " " + px[row + b.w * 3 / 4].ToString("x8"));
            }
        }
        '@

        """.trimIndent()

    private val FIRST = Color(0xFFC86432)
    private val SECOND = Color(0xFF3264C8)

    private const val TRANSLUCENT = 0.5f
    private const val SMALL_DP = 16
    private const val BIG_DP = 24
    private const val SCALE_STEP = 0.5f
    private const val MILLI = 1000f
    private const val HEX = 16

    // 8-bit channels read back from a premultiplied surface.
    private const val TOLERANCE = 0.02f
    private const val WINDOW_X_DP = 420
    private const val WINDOW_Y_DP = 160
    private const val WINDOW_W_DP = 360
    private const val WINDOW_H_DP = 240
    private const val SETTLE_MILLIS = 600L
    private const val POWERSHELL_TIMEOUT_SECONDS = 15L
    private const val TIMEOUT_MILLIS = 60_000L
}
