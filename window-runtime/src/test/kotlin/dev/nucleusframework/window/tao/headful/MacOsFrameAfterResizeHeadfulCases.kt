package dev.nucleusframework.window.tao.headful

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowState
import dev.nucleusframework.core.runtime.Platform
import java.awt.Rectangle
import kotlin.math.roundToInt

/**
 * The frame after a resize reaches the screen when it changes the content
 * (#1135). The macOS host presents a resize in its own turn and skips the
 * render-loop frame behind it; an effect keyed on the window size changes the
 * content in exactly that frame, and nothing moves afterwards.
 */
internal object MacOsFrameAfterResizeHeadfulCases {
    fun all(): List<TaoWindowTestCase> = listOf(contentChangedByTheResizeIsPresented())

    private fun contentChangedByTheResizeIsPresented(): TaoWindowTestCase {
        val windowState = WindowState(size = DpSize(NARROW_DP.dp, HEIGHT_DP.dp))
        return TaoWindowTestCase(
            name = "#1135 content changed in the frame after a resize is presented",
            skip = { "macOS only".takeIf { Platform.Current != Platform.MacOS } },
            paintDefaultBackground = false,
            windowState = windowState,
            content = {
                val size = LocalWindowInfo.current.containerSize
                var shown by remember { mutableStateOf(size) }
                LaunchedEffect(size) { shown = size }
                Box(Modifier.fillMaxSize().background(if (shown.width > shown.height * 2) Color.Red else Color.Blue))
            },
        ) {
            awaitUntil("window mapped") { window.hasRealFramePx() }
            window.setAlwaysOnTop(true)
            window.focus()
            settle(REST_MILLIS)
            val seen =
                (0 until RESIZES).map { step ->
                    val wide = step % 2 == 0
                    windowState.size = DpSize((if (wide) WIDE_DP else NARROW_DP).dp, HEIGHT_DP.dp)
                    settle(REST_MILLIS)
                    val expected = if (wide) "red" else "blue"
                    expected to awaitCenterColor(expected)
                }
            check(seen.all { (expected, actual) -> expected == actual }) {
                "stale content after ${seen.count { it.first != it.second }} of $RESIZES resizes " +
                    "(expected to on screen): $seen"
            }
        }
    }

    /**
     * [centerColor] once it is [expected], or the last one read. Reading again
     * cannot hide a stale frame, which nothing repaints; it does outlast
     * something else on the desktop passing over the window.
     */
    private suspend fun TaoWindowTestScope.awaitCenterColor(expected: String): String {
        repeat(EXTRA_READS) {
            val color = centerColor()
            if (color == expected) return color
            settle(REST_MILLIS)
        }
        return centerColor()
    }

    /** The colour on screen at the window's centre; the display's profile shifts it, so only its dominant channel. */
    private suspend fun TaoWindowTestScope.centerColor(): String {
        val bounds = requireNotNull(bounds()) { "the window has no bounds" }
        val scale = window.scaleFactor
        val centerX = ((bounds[0] + bounds[2] / 2) / scale).roundToInt()
        val centerY = ((bounds[1] + bounds[3] / 2) / scale).roundToInt()
        val region = Rectangle(centerX, centerY, 1, 1)
        val image =
            checkNotNull(HeadfulRobot.capture(region)) {
                HeadfulRobot.unavailableReason ?: "the screen could not be read"
            }
        val pixel = java.awt.Color(image.getRGB(0, 0))
        return when {
            pixel.red > DOMINANT && pixel.blue < DOMINANT -> "red"
            pixel.blue > DOMINANT && pixel.red < DOMINANT -> "blue"
            else -> "$pixel"
        }
    }

    private const val NARROW_DP = 400
    private const val WIDE_DP = 700
    private const val HEIGHT_DP = 300
    private const val RESIZES = 12
    private const val REST_MILLIS = 400L
    private const val EXTRA_READS = 3
    private const val DOMINANT = 128
}
