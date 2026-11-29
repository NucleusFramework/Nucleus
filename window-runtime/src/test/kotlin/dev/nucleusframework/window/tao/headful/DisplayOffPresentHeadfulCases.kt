package dev.nucleusframework.window.tao.headful

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.window.WindowBackground
import dev.nucleusframework.window.tao.DecoratedWindow
import dev.nucleusframework.window.tao.LocalTaoWindow
import dev.nucleusframework.window.tao.TaoWindow
import dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * A window paints once the console display comes back, whatever happened to
 * its presents while the display was off (#962).
 *
 * While Windows has the display powered off (idle timeout, `SC_MONITORPOWER`),
 * DWM composes nothing and every swap is dropped, though it reports success.
 * A window created in that state stayed on its erase colour (white by default)
 * for good — its show presents never reached DWM, and a scene with nothing new
 * to draw never presented again — and a window already open kept the frame
 * from before the display went off. Both on AMD (the report) and NVIDIA.
 *
 * Opt-in (`-Dnucleus.tao.headful.displayOff=true`): it powers the monitor off
 * for a few seconds (`SC_MONITORPOWER 2`) and wakes it with a one-pixel mouse
 * move, which nobody running the suite at their desk wants by default.
 */
internal object DisplayOffPresentHeadfulCases {
    fun all(): List<TaoWindowTestCase> = listOf(windowsPaintOnceTheDisplayIsBack())

    private fun skipReason(): String? =
        when {
            Platform.Current != Platform.Windows -> "Windows only: the console display state is a Windows power state"
            !NativeTaoWindowsNativeViewBridge.isLoaded -> "nucleus_tao_windows_native_view not loaded"
            System.getProperty("nucleus.tao.headful.displayOff") != "true" ->
                "opt-in: -Dnucleus.tao.headful.displayOff=true (turns the monitor off, see KDoc)"
            else -> null
        }

    private fun windowsPaintOnceTheDisplayIsBack(): TaoWindowTestCase {
        val opened = mutableStateOf(false)
        val caseColour = mutableStateOf(BEFORE)
        var openedWindow: TaoWindow? = null
        return TaoWindowTestCase(
            name = "windows a window opened while the display is off paints once it is back",
            skip = ::skipReason,
            timeoutMillis = TIMEOUT_MILLIS,
            paintDefaultBackground = false,
            size = DpSize(CASE_W_DP.dp, CASE_H_DP.dp),
            content = {
                WindowBackground(ERASE)
                Box(Modifier.fillMaxSize().background(caseColour.value))
            },
            applicationContent = {
                if (opened.value) {
                    DecoratedWindow(
                        onCloseRequest = { opened.value = false },
                        state =
                            WindowState(
                                position = WindowPosition(OPEN_X_DP.dp, OPEN_Y_DP.dp),
                                size = DpSize(OPEN_W_DP.dp, OPEN_H_DP.dp),
                            ),
                        title = "tao-headful: opened while the display is off",
                        alwaysOnTop = true,
                    ) {
                        openedWindow = LocalTaoWindow.current
                        // Not FILL: a window whose presents were all lost would
                        // still show its erase, and must not pass for painted.
                        WindowBackground(ERASE)
                        Box(Modifier.fillMaxSize().background(FILL))
                    }
                }
            },
        ) {
            awaitUntil("window mapped") { window.hasRealFramePx() }
            window.setAlwaysOnTop(true)
            settle()
            val caseHwnd = window.nativeHandle
            check(clientShows(caseHwnd, BEFORE) > MIN_COVERAGE) {
                "case window not painted before the display went off"
            }

            DisplayPower.off()
            try {
                settle(DISPLAY_OFF_SETTLE_MILLIS)
                opened.value = true
                // The already-visible window draws something new in the dark.
                caseColour.value = AFTER
                awaitUntil("window opened in the dark") { openedWindow?.nativeHandle?.let { it != 0L } == true }
                settle(DARK_MILLIS)
            } finally {
                DisplayPower.wake()
            }

            val woken = System.nanoTime()
            val openedHwnd = requireNotNull(openedWindow).nativeHandle
            val painted =
                awaitUntilOrTimeout(RECOVERY_TIMEOUT_MILLIS) {
                    clientShows(openedHwnd, FILL) > MIN_COVERAGE && clientShows(caseHwnd, AFTER) > MIN_COVERAGE
                }
            val waitedMillis = (System.nanoTime() - woken) / 1_000_000
            val openedSummary = describe(openedHwnd, FILL)
            val caseSummary = describe(caseHwnd, AFTER)
            println(
                "[display-off] ${waitedMillis}ms after the wake — opened in the dark: $openedSummary; " +
                    "already open: $caseSummary",
            )
            opened.value = false
            check(painted) {
                "after the display came back: window opened in the dark shows $openedSummary; " +
                    "window already open shows $caseSummary"
            }
        }
    }

    /** Share of the client area (DWM's copy, `PrintWindow`) showing [colour]. */
    private fun clientShows(
        hwnd: Long,
        colour: Color,
    ): Double {
        val pixels = NativeTaoWindowsNativeViewBridge.nativeDiagPrintClient(hwnd) ?: return 0.0
        return share(pixels, colour.toArgb())
    }

    private fun share(
        pixels: IntArray,
        argb: Int,
    ): Double {
        val w = pixels[0]
        val h = pixels[1]
        var matching = 0
        var total = 0
        // Below the title bar band, inset from the edges.
        for (y in h / 4 until h - EDGE_INSET_PX step SAMPLE_STEP_PX) {
            for (x in EDGE_INSET_PX until w - EDGE_INSET_PX step SAMPLE_STEP_PX) {
                total++
                if (pixels[2 + y * w + x].sameColour(argb)) matching++
            }
        }
        return if (total == 0) 0.0 else matching.toDouble() / total
    }

    private fun describe(
        hwnd: Long,
        expected: Color,
    ): String {
        val pixels = NativeTaoWindowsNativeViewBridge.nativeDiagPrintClient(hwnd) ?: return "no PrintWindow copy"

        fun pct(argb: Int) = "%.0f%%".format(share(pixels, argb) * 100)
        return "expected ${pct(expected.toArgb())}, white ${pct(Color.White.toArgb())}, " +
            "black ${pct(Color.Black.toArgb())}, erase ${pct(ERASE.toArgb())}, before ${pct(BEFORE.toArgb())}"
    }

    private fun Int.sameColour(other: Int): Boolean =
        abs((this shr 16 and 0xFF) - (other shr 16 and 0xFF)) <= TOLERANCE &&
            abs((this shr 8 and 0xFF) - (other shr 8 and 0xFF)) <= TOLERANCE &&
            abs((this and 0xFF) - (other and 0xFF)) <= TOLERANCE

    /**
     * The console display's power state, driven the way the reporter did:
     * `SC_MONITORPOWER 2` broadcast to turn it off, a one-pixel mouse move to
     * bring it back (`SC_MONITORPOWER -1` no longer wakes it on Windows 8+).
     */
    private object DisplayPower {
        private const val PINVOKE =
            "Add-Type -Namespace Nucleus -Name Power -MemberDefinition '" +
                "[DllImport(\"user32.dll\")] public static extern IntPtr SendMessageTimeout(" +
                "IntPtr h, uint m, IntPtr w, IntPtr l, uint f, uint t, out IntPtr r);" +
                "[DllImport(\"user32.dll\")] public static extern void mouse_event(" +
                "uint f, int dx, int dy, uint d, IntPtr e);';"

        fun off() =
            powershell(
                "\$r = [IntPtr]::Zero; " +
                    "[void][Nucleus.Power]::SendMessageTimeout([IntPtr]0xFFFF, 0x0112, [IntPtr]0xF170, " +
                    "[IntPtr]2, 2, 2000, [ref]\$r)",
            )

        fun wake() =
            powershell(
                "[Nucleus.Power]::mouse_event(1, 1, 0, 0, [IntPtr]::Zero); " +
                    "Start-Sleep -Milliseconds 50; " +
                    "[Nucleus.Power]::mouse_event(1, -1, 0, 0, [IntPtr]::Zero)",
            )

        private fun powershell(script: String) {
            // Encoded: Java's Windows command-line quoting mangles the
            // script's own double quotes.
            val encoded =
                java.util.Base64
                    .getEncoder()
                    .encodeToString((PINVOKE + script).toByteArray(Charsets.UTF_16LE))
            val process =
                ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded)
                    .redirectErrorStream(true)
                    .start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor(POWERSHELL_TIMEOUT_SECONDS, TimeUnit.SECONDS) && process.exitValue() == 0) {
                "powershell failed: $output"
            }
        }
    }

    private val BEFORE = Color(0xFF1E88E5)
    private val AFTER = Color(0xFFFB8C00)
    private val FILL = Color(0xFF43A047)
    private val ERASE = Color(0xFF8E24AA)

    private const val CASE_W_DP = 320
    private const val CASE_H_DP = 240
    private const val OPEN_X_DP = 420
    private const val OPEN_Y_DP = 160
    private const val OPEN_W_DP = 360
    private const val OPEN_H_DP = 260
    private const val DISPLAY_OFF_SETTLE_MILLIS = 2_500L
    private const val DARK_MILLIS = 3_000L
    private const val RECOVERY_TIMEOUT_MILLIS = 8_000L
    private const val TIMEOUT_MILLIS = 60_000L
    private const val POWERSHELL_TIMEOUT_SECONDS = 30L
    private const val MIN_COVERAGE = 0.9
    private const val EDGE_INSET_PX = 8
    private const val SAMPLE_STEP_PX = 6
    private const val TOLERANCE = 12
}
