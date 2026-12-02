package dev.nucleusframework.window.tao.headful

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.nucleusframework.core.runtime.Platform
import kotlinx.coroutines.isActive
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * #1011 — a frame rendered from a window's own resize (`windowDidResize:` on
 * macOS, #953) must be free to call back into the native bridge for that
 * window. The loop used to apply `setInnerSize` with the global window map
 * locked, so the frame's first `outerBoundsPx()` / `nsWindowHandle` /
 * `setCursorIcon` waited on a lock its own thread held: the app froze.
 *
 * Every frame (a `withFrameNanos` loop, the issue's `Animatable` callback) and
 * every recomposition reads the window's bounds and handle while the driver
 * grows the window one step per frame. A regression hangs the suite.
 */
internal object ResizeFrameNativeCallsHeadfulCases {
    fun all(): List<TaoWindowTestCase> = listOf(resizeFrameCallsIntoNativeBridge())

    private fun resizeFrameCallsIntoNativeBridge(): TaoWindowTestCase {
        val probing = AtomicBoolean(false)
        val frameReads = AtomicInteger(0)
        val step = mutableIntStateOf(0)
        return TaoWindowTestCase(
            name = "#1011 a resize frame can read the window's bounds and handle",
            size = DpSize(START_W_DP.dp, START_H_DP.dp),
            content = {
                val window = window
                LaunchedEffect(Unit) {
                    while (isActive) {
                        withFrameNanos {
                            if (probing.get()) {
                                window.outerBoundsPx()
                                frameReads.incrementAndGet()
                            }
                        }
                    }
                }
                val current = step.intValue
                SideEffect {
                    if (current > 0 && Platform.Current == Platform.MacOS) window.nsWindowHandle
                }
            },
        ) {
            awaitUntil("window mapped") { window.hasRealFramePx() }
            settle()
            probing.set(true)
            for (i in 1..STEPS) {
                step.intValue = i
                window.setInnerSize(START_W_DP + i * STEP_DP, START_H_DP.toDouble())
                withFrameNanos { }
            }
            settle()
            probing.set(false)
            System.err.println("[#1011] ${frameReads.get()} frame reads over $STEPS resize steps")
            check(frameReads.get() >= STEPS) { "only ${frameReads.get()} frames ran over $STEPS resize steps" }
        }
    }

    private const val START_W_DP = 480
    private const val START_H_DP = 360
    private const val STEP_DP = 8.0
    private const val STEPS = 30
}
