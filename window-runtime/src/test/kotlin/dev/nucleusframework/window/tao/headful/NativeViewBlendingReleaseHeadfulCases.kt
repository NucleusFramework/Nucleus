package dev.nucleusframework.window.tao.headful

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.window.tao.LocalTaoWindow
import dev.nucleusframework.window.tao.NativeView
import dev.nucleusframework.window.tao.NucleusPlatformView
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * #901 — on Windows the blending overlay renders the host scene a second time
 * (`renderBlendingFrame`), and that pass recomposes. A `NativeView` leaving
 * composition there released the overlay while the overlay's own frame was
 * still on the stack: the frame then flushed with no context bound and
 * presented the freed overlay (`EXCEPTION_ACCESS_VIOLATION` in
 * `nativeSwapBuffers`).
 *
 * The removal is timed the way a navigation exit transition times it: a frame
 * loop ticked by the main pass writes the state that removes the view, and the
 * overlay pass, the next to run a frame, recomposes it. Each cycle checks the
 * view really left from that pass. One case unmounts the view (the last one
 * releases the overlay); the other replaces it by a fresh one in the same
 * recomposition (the overlay is released and recreated mid-frame), and the
 * fresh view's overlay must render in turn. A crash kills the suite.
 */
internal object NativeViewBlendingReleaseHeadfulCases {
    fun all(): List<TaoWindowTestCase> =
        listOf(removedDuringTheOverlayPass(replace = false), removedDuringTheOverlayPass(replace = true))

    private fun removedDuringTheOverlayPass(replace: Boolean): TaoWindowTestCase {
        val fixture = Fixture(replace)
        val action = if (replace) "replaced" else "unmounted"
        return TaoWindowTestCase(
            name = "#901 a NativeView $action during the blending-overlay pass releases the overlay safely",
            skip = { windowsOnly() ?: NativeProbe.skipReason() },
            content = { fixture.Content() },
        ) {
            repeat(CYCLES) { cycle ->
                fixture.mounted.value = true
                awaitUntil("cycle $cycle: the view is mounted and the overlay pass runs", detail = fixture::describe) {
                    fixture.overlayPasses.get() >= MIN_OVERLAY_PASSES
                }
                fixture.armed.set(true)
                awaitUntil("cycle $cycle: the view is $action", detail = fixture::describe) {
                    fixture.disposals.get() == cycle + 1
                }
                check(fixture.disposalsInOverlayPass.get() == cycle + 1) {
                    "cycle $cycle: the view was not $action from the overlay pass — ${fixture.describe()}"
                }
            }
            if (replace) {
                awaitUntil("the last replacement's overlay renders", detail = fixture::describe) {
                    fixture.overlayPasses.get() >= MIN_OVERLAY_PASSES
                }
            }
            // Frames keep coming once the overlays are gone or replaced.
            fixture.ticking.value = true
            awaitUntil("the window keeps rendering", detail = fixture::describe) {
                fixture.framesAfter.get() > MIN_OVERLAY_PASSES
            }
        }
    }

    private class Fixture(
        private val replace: Boolean,
    ) {
        val mounted = mutableStateOf(false)

        /** Keys the view: a new value replaces it by a fresh one. */
        val generation = mutableIntStateOf(0)
        val ticking = mutableStateOf(false)

        /** Remove the view from the next overlay pass. */
        val armed = AtomicBoolean(false)

        /** Overlay passes the current view has seen. */
        val overlayPasses = AtomicInteger()
        val disposals = AtomicInteger()
        val disposalsInOverlayPass = AtomicInteger()
        val framesAfter = AtomicInteger()

        /** Held until the next cycle, so the blocks stay taken while the frame finishes. */
        private var spray: List<ByteBuffer> = emptyList()

        /**
         * A freed overlay still holds its old bytes until the heap hands its
         * block out again — a present on it then reads a NULL texture and
         * quietly returns, which is why the reported crash is intermittent.
         * Direct buffers are `malloc`ed from the same process heap the
         * overlay's native state was freed to: taking every free block of its
         * size and filling it makes a later use of the freed state fault every
         * time, the way the report's `reading address 0x…47` did.
         */
        fun reuseFreedOverlayMemory() {
            spray =
                SPRAY_SIZES.flatMap { size ->
                    List(SPRAY_COUNT) {
                        ByteBuffer.allocateDirect(size).apply {
                            while (hasRemaining()) put(SPRAY_BYTE)
                        }
                    }
                }
        }

        fun describe(): String =
            "mounted=${mounted.value} generation=${generation.intValue} armed=${armed.get()} " +
                "overlayPasses=${overlayPasses.get()} disposals=${disposals.get()} " +
                "inOverlayPass=${disposalsInOverlayPass.get()} framesAfter=${framesAfter.get()}"

        @Composable
        fun Content() {
            val window = LocalTaoWindow.current ?: return
            Box(Modifier.fillMaxSize().padding(PAD_DP.dp)) {
                if (mounted.value) {
                    key(generation.intValue) {
                        NativeView(
                            factory = {
                                overlayPasses.set(0)
                                val probe =
                                    requireNotNull(NativeProbe.create(window)) { "the platform refused a probe" }
                                object : NucleusPlatformView.HWnd {
                                    override val hwndHandle: Long get() = probe.handle

                                    override fun dispose() {
                                        // Same onDispose as the host detach that releases the overlay.
                                        if (inOverlayPass()) {
                                            disposalsInOverlayPass.incrementAndGet()
                                            reuseFreedOverlayMemory()
                                        }
                                        disposals.incrementAndGet()
                                        probe.platformView.dispose()
                                    }
                                }
                            },
                            modifier = Modifier.size(VIEW_DP.dp),
                        )
                        LaunchedEffect(Unit) { removeFromTheOverlayPass() }
                    }
                }
                if (ticking.value) {
                    LaunchedEffect(Unit) {
                        while (true) withFrameNanos { framesAfter.incrementAndGet() }
                    }
                }
            }
        }

        private suspend fun removeFromTheOverlayPass() {
            while (true) {
                // Both passes tick the frame clock; the block runs inside the pass that ticked.
                if (withFrameNanos { inOverlayPass() }) {
                    overlayPasses.incrementAndGet()
                    continue
                }
                // Ticked by the main pass: only a frame recomposes, and the next one to run is the
                // overlay's, so the write below removes the view from the overlay pass.
                if (armed.compareAndSet(true, false)) {
                    if (replace) generation.intValue++ else mounted.value = false
                    return
                }
            }
        }
    }

    /** Whether the caller runs inside the overlay's render of the host scene. */
    private fun inOverlayPass(): Boolean =
        Thread.currentThread().stackTrace.any { it.methodName == "renderBlendingFrame" }

    private fun windowsOnly(): String? =
        "Windows only: the blending overlay is a Windows surface".takeIf { Platform.Current != Platform.Windows }

    // x64 `OverlayState` (1168 bytes) and `DcompSurface` (104 bytes), and the
    // size classes around them in case either struct grows a field.
    private val SPRAY_SIZES = (88..136 step 8) + (1120..1232 step 16)
    private const val SPRAY_COUNT = 2_000
    private const val SPRAY_BYTE: Byte = 0x41

    private const val CYCLES = 5
    private const val MIN_OVERLAY_PASSES = 3
    private const val PAD_DP = 40
    private const val VIEW_DP = 200
}
