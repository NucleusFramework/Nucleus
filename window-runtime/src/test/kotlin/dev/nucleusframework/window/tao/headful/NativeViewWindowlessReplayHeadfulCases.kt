package dev.nucleusframework.window.tao.headful

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.window.tao.NativeView
import dev.nucleusframework.window.tao.NucleusPlatformView
import dev.nucleusframework.window.tao.ffi.NativeTaoBridge
import dev.nucleusframework.window.tao.ffi.NativeTaoWindowsNativeViewBridge
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * A Windows `NativeView` whose platform view has no HWND (`hwndHandle == 0`,
 * the way WebView2 composition hosting embeds) gets the pointer events
 * Compose leaves unconsumed replayed onto the Tao HWND itself, for an
 * embedder's subclass of that window to pick up. With no subclass taking
 * them, the replay reached Tao's own window procedure while Tao's event
 * handler was still on the stack: Tao buffered it and dispatched it right
 * after the replay returned, as a fresh press over the view, which was
 * replayed again — the event loop never returned to its message pump.
 *
 * Real queued messages (posted to the window, not dispatched in-process), so
 * Tao's procedure and its runner are on the path, with nothing subclassing the
 * window. Each press, release and wheel notch over the view must reach Compose
 * exactly once, and the loop must keep running.
 */
internal object NativeViewWindowlessReplayHeadfulCases {
    fun all(): List<TaoWindowTestCase> = listOf(clicksAndWheelOverAWindowlessViewKeepTheLoopRunning())

    private fun clicksAndWheelOverAWindowlessViewKeepTheLoopRunning(): TaoWindowTestCase {
        val fixture = Fixture()
        return TaoWindowTestCase(
            name = "Windows NativeView without an HWND: an unconsumed click is replayed once, the loop keeps running",
            skip = {
                when {
                    Platform.Current != Platform.Windows -> "Windows only — the replay targets the Tao HWND"
                    !NativeTaoWindowsNativeViewBridge.isLoaded -> "nucleus_tao_windows_native_view not loaded"
                    else -> null
                }
            },
            // The window lays its content out in a column: the default backdrop would take all of it.
            paintDefaultBackground = false,
            content = { fixture.Content() },
        ) {
            awaitUntil("the view is laid out", detail = fixture::describe) { fixture.viewRect?.isEmpty == false }
            val hwnd = NativeTaoBridge.nativeHwndHandle(window.handle)
            check(hwnd != 0L) { "no HWND for the case window" }
            val center = requireNotNull(fixture.viewRect).center
            val x = center.x.roundToInt()
            val y = center.y.roundToInt()

            // A frozen loop runs no driver at all, so the case could only time out
            // through the suite's global watchdog: say what froze instead. The
            // fixture asks for a frame every vsync, so frames stopping is the freeze.
            val done = AtomicInteger()
            thread(isDaemon = true, name = "windowless-replay-freeze-guard") {
                var lastFrames = -1
                var lastProgress = System.nanoTime()
                while (done.get() == 0) {
                    Thread.sleep(GUARD_POLL_MILLIS)
                    val frames = fixture.frames.get()
                    if (frames != lastFrames) {
                        lastFrames = frames
                        lastProgress = System.nanoTime()
                    }
                    val stalledMillis = (System.nanoTime() - lastProgress) / NANOS_PER_MILLI
                    if (done.get() == 0 && stalledMillis > FREEZE_MILLIS) {
                        System.err.println(
                            "FAIL: the Tao event loop froze on a pointer replayed from a NativeView " +
                                "without an HWND (no frame for ${stalledMillis}ms) — ${fixture.describe()}",
                        )
                        Runtime.getRuntime().halt(FREEZE_EXIT_CODE)
                    }
                }
            }
            try {
                post(hwnd, WM_MOUSEMOVE, 0, x, y)
                awaitUntil("the pointer is over the view", detail = fixture::describe) { fixture.moves.get() > 0 }

                repeat(CLICKS) { click ->
                    post(hwnd, WM_LBUTTONDOWN, MK_LBUTTON, x, y)
                    post(hwnd, WM_LBUTTONUP, 0, x, y)
                    awaitUntil("click $click reached Compose", detail = fixture::describe) {
                        fixture.releases.get() >= click + 1
                    }
                }
                post(hwnd, WM_MOUSEWHEEL, WHEEL_DELTA shl WHEEL_SHIFT, x, y)
                awaitUntil("the wheel notch reached Compose", detail = fixture::describe) {
                    fixture.scrolls.get() >= 1
                }

                // Room for a buffered echo to be (wrongly) dispatched, then frames still come.
                val framesBefore = fixture.frames.get()
                awaitUntil("the window keeps rendering", detail = fixture::describe) {
                    fixture.frames.get() > framesBefore + SETTLE_FRAMES
                }
                check(fixture.presses.get() == CLICKS && fixture.releases.get() == CLICKS) {
                    "each click must reach Compose once, not echo back from the replay — ${fixture.describe()}"
                }
                check(fixture.scrolls.get() == 1) {
                    "the wheel notch must reach Compose once, not echo back from the replay — ${fixture.describe()}"
                }
            } finally {
                done.set(1)
            }
        }
    }

    private fun post(
        hwnd: Long,
        msg: Int,
        wParam: Int,
        x: Int,
        y: Int,
    ) {
        check(NativeTaoWindowsNativeViewBridge.nativeDiagPostMouse(hwnd, msg, wParam, x, y)) {
            "PostMessage(0x${msg.toString(HEX)}) refused"
        }
    }

    private class Fixture {
        @Volatile var viewRect: Rect? = null
        val moves = AtomicInteger()
        val presses = AtomicInteger()
        val releases = AtomicInteger()
        val scrolls = AtomicInteger()
        val frames = AtomicInteger()

        fun describe(): String =
            "view=$viewRect moves=${moves.get()} presses=${presses.get()} releases=${releases.get()} " +
                "scrolls=${scrolls.get()} frames=${frames.get()}"

        @androidx.compose.runtime.Composable
        fun Content() {
            Box(
                Modifier.fillMaxSize().pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            // Initial pass: counted before the view's interop replays it.
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            when (event.type) {
                                PointerEventType.Enter, PointerEventType.Move -> moves.incrementAndGet()
                                PointerEventType.Press -> presses.incrementAndGet()
                                PointerEventType.Release -> releases.incrementAndGet()
                                PointerEventType.Scroll -> scrolls.incrementAndGet()
                            }
                        }
                    }
                },
            ) {
                Box(
                    Modifier
                        .padding(PAD_DP.dp)
                        .size(VIEW_DP.dp)
                        .onGloballyPositioned { viewRect = Rect(it.positionInWindow(), it.size.toSize()) },
                ) {
                    NativeView(
                        factory = {
                            // Composition hosting: nothing to parent, nothing subclassing the window.
                            object : NucleusPlatformView.HWnd {
                                override val hwndHandle: Long = 0L

                                override fun dispose() = Unit
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            LaunchedEffect(Unit) {
                while (true) withFrameNanos { frames.incrementAndGet() }
            }
        }
    }

    private const val WM_MOUSEMOVE = 0x0200
    private const val WM_LBUTTONDOWN = 0x0201
    private const val WM_LBUTTONUP = 0x0202
    private const val WM_MOUSEWHEEL = 0x020A
    private const val MK_LBUTTON = 0x0001
    private const val WHEEL_DELTA = 120
    private const val WHEEL_SHIFT = 16
    private const val HEX = 16

    private const val CLICKS = 3
    private const val SETTLE_FRAMES = 10
    private const val PAD_DP = 80
    private const val VIEW_DP = 200

    private const val GUARD_POLL_MILLIS = 250L
    private const val FREEZE_MILLIS = 8_000L
    private const val NANOS_PER_MILLI = 1_000_000L
    private const val FREEZE_EXIT_CODE = 3
}
