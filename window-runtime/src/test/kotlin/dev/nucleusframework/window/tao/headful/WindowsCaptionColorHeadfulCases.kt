package dev.nucleusframework.window.tao.headful

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.nucleusframework.window.WindowBackground
import dev.nucleusframework.window.WindowsBackdrop
import dev.nucleusframework.window.WindowsBackdropStyle
import dev.nucleusframework.window.tao.TaoWindow
import dev.nucleusframework.window.tao.ffi.NativeTaoBridge
import dev.nucleusframework.window.tao.ffi.NativeTaoWindowsDecoBridge
import dev.nucleusframework.window.tao.setCaptionColor
import java.awt.Rectangle
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * `TaoWindow.setCaptionColor` on system-framed windows (#841). DWM does not
 * give `DWMWA_CAPTION_COLOR` back, so the caption is read from the screen.
 */
internal object WindowsCaptionColorHeadfulCases {
    private const val FIRST_WINDOWS_11_BUILD = 22000
    private const val CHANNEL_TOLERANCE = 3
    private const val RGB_MASK = 0xFFFFFF
    private const val CAPTION_TIMEOUT_MILLIS = 5_000L
    private const val CAPTION_POLL_MILLIS = 50L

    private val green = Color(0xFF2E7D32)

    fun all(): List<TaoWindowTestCase> = listOf(windowCaptionColor(), dialogCaptionColor())

    private fun windowCaptionColor(): TaoWindowTestCase {
        val background = mutableStateOf(Color.Black)
        val mica = mutableStateOf(false)
        return TaoWindowTestCase(
            name = "caption colour: survives theme, backdrop and fullscreen changes, then resets",
            skip = ::skipReason,
            systemDecorations = true,
            size = DpSize(480.dp, 320.dp),
            paintDefaultBackground = false,
            content = {
                WindowBackground(background.value)
                if (mica.value) WindowsBackdrop(WindowsBackdropStyle.Mica)
            },
            driver = {
                awaitUntil("window mapped") { bounds() != null }
                window.setAlwaysOnTop(true)
                settle()
                val hwnd = NativeTaoBridge.nativeHwndHandle(window.handle)

                window.setCaptionColor(green)
                awaitCaption("the app's colour", window) { it.matches(green) }

                background.value = Color.White
                awaitUntil("light theme pushed") { !NativeTaoWindowsDecoBridge.nativeIsImmersiveDarkMode(hwnd) }
                settle()
                awaitCaption("the app's colour after a theme push", window) { it.matches(green) }

                mica.value = true
                awaitUntil("backdrop armed") { NativeTaoWindowsDecoBridge.nativeIsBackdropActive(hwnd) }
                awaitCaption("the backdrop's caption", window) { !it.matches(green) }
                mica.value = false
                awaitCaption("the app's colour after the backdrop", window) { it.matches(green) }

                window.setFullscreen(true)
                awaitUntil("fullscreen") { window.isFullscreen }
                settle()
                window.setFullscreen(false)
                awaitUntil("windowed again") { !window.isFullscreen }
                awaitCaption("the app's colour after fullscreen", window) { it.matches(green) }

                window.setCaptionColor(Color.Unspecified)
                awaitCaption("the system's caption", window) { !it.matches(green) }
            },
        )
    }

    private fun dialogCaptionColor(): TaoWindowTestCase =
        TaoWindowTestCase(
            name = "caption colour: applies to a dialog",
            skip = ::skipReason,
            systemDecorations = true,
            dialogSize = DpSize(360.dp, 200.dp),
            dialogParentedToWindow = true,
            dialogContent = {},
            driver = {
                val dialog = checkNotNull(dialogWindow) { "dialog window" }
                awaitUntil("dialog mapped") { dialog.hasRealFramePx() }
                dialog.setAlwaysOnTop(true)
                settle()
                dialog.setCaptionColor(green)
                awaitCaption("the app's colour", dialog) { it.matches(green) }
            },
        )

    private fun skipReason(): String? {
        if (!System.getProperty("os.name", "").startsWith("Windows")) return "Windows-only"
        val build =
            ProcessBuilder("cmd", "/c", "ver")
                .start()
                .inputStream
                .bufferedReader()
                .readText()
                .let { Regex("""10\.0\.(\d+)""").find(it) }
                ?.groupValues
                ?.get(1)
                ?.toInt() ?: 0
        return if (build < FIRST_WINDOWS_11_BUILD) "DWMWA_CAPTION_COLOR needs Windows 11" else null
    }

    private suspend fun TaoWindowTestScope.awaitCaption(
        expectation: String,
        target: TaoWindow,
        matches: (Int) -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + CAPTION_TIMEOUT_MILLIS
        var last: Int
        do {
            settle(CAPTION_POLL_MILLIS)
            last = captionRgb(target)
        } while (!matches(last) && System.currentTimeMillis() < deadline)
        check(matches(last)) { "expected $expectation, the caption is #%06x".format(last) }
    }

    /** The most frequent colour of the caption between the title and the buttons. */
    private suspend fun captionRgb(target: TaoWindow): Int {
        val rect = checkNotNull(target.outerBoundsPx())
        val scale = target.scaleFactor
        val region =
            Rectangle(
                ((rect[0] + rect[2] / 2) / scale).roundToInt(),
                (rect[1] / scale).roundToInt() + 8,
                30,
                12,
            )
        val image =
            checkNotNull(HeadfulRobot.capture(region)) {
                "screen capture unavailable: ${HeadfulRobot.unavailableReason}"
            }
        return (0 until image.height)
            .flatMap { y -> (0 until image.width).map { x -> image.getRGB(x, y) and RGB_MASK } }
            .groupingBy { it }
            .eachCount()
            .maxBy { it.value }
            .key
    }

    private fun Int.matches(color: Color): Boolean {
        val expected = color.toArgb()
        return listOf(0, 8, 16).all { shift ->
            abs(((this shr shift) and 0xFF) - ((expected shr shift) and 0xFF)) <= CHANNEL_TOLERANCE
        }
    }
}
