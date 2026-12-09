package dev.nucleusframework.window.tao.headful

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.window.tao.LinuxGraphicsRecovery
import dev.nucleusframework.window.tao.TaoApplication
import dev.nucleusframework.window.tao.TaoWindow
import dev.nucleusframework.window.tao.ffi.NativeTaoEglBridge
import dev.nucleusframework.window.tao.popup.TaoPopupSceneLayerLinux
import dev.nucleusframework.window.tao.scene.TaoComposeSceneHostLinux
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Rectangle
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * #1045 on Linux — a graphics device loss (GPU reset, driver reset, NVIDIA
 * video memory purged by a suspend/resume) used to leave every window blank
 * for good: the EGL contexts were not robust, nothing read a reset, and a lost
 * context silently drew nothing.
 *
 * Each case marks a live context lost and expects [LinuxGraphicsRecovery] to
 * rebuild every renderer — a fresh robust EGL context and Skia context per
 * window and per native popup — while the Compose scene, its composition and
 * its state stay, and to report the outcome to `onGraphicsDeviceLost` once.
 *
 * - The simulated loss latches the native loss flag without touching the GPU:
 *   what an innocent context sees after another client reset the GPU, and the
 *   path every driver (llvmpipe on CI included) can take.
 * - The real one (`NUCLEUS_TAO_DEBUG_GPU_HANG=1`) submits a fragment shader
 *   that loops ~2^31 times per pixel on the window's own context: the driver's
 *   watchdog resets the channel and the robust context reports
 *   `GL_GUILTY_CONTEXT_RESET`. No root needed, but the screen may freeze for
 *   the length of the driver's timeout, hence opt-in.
 *
 * Where the AWT Robot can read the screen (an X server, no Wayland session),
 * the window's pixels are checked after the rebuild too.
 */
internal object LinuxGraphicsDeviceLossHeadfulCases {
    private const val CASE_DP = 320
    private const val POPUP_DP = 120
    private const val RECOVERY_TIMEOUT_MILLIS = 20_000L
    private const val HANG_TIMEOUT_MILLIS = 60_000L
    private const val FRAMES_AFTER_RECOVERY = 5
    private const val SAMPLE_PX = 24
    private const val TOLERANCE = 6
    private const val RGB_MASK = 0xFFFFFF

    private val BEFORE = Color(0xFF1E88E5)
    private val AFTER = Color(0xFFE53935)
    private val POPUP_FILL = Color(0xFF43A047)

    fun all(): List<TaoWindowTestCase> =
        listOf(
            simulatedLossCase(),
            simulatedLossWithPopupCase(),
            realGpuHangCase(),
        )

    private fun linuxOnly(): String? = if (Platform.Current != Platform.Linux) "Linux only: the EGL renderer" else null

    /** One window's observable state: what it last drew, how often, and the composition it drew from. */
    private class Probe {
        val fill = mutableStateOf(BEFORE)
        val frames = AtomicInteger()
        val drawnArgb = AtomicInteger()
        val compositionToken = AtomicReference<Any?>()
        val results = CopyOnWriteArrayList<Boolean>()

        @Composable
        fun Content() {
            // Remembered once per composition: a rebuilt composition would mint another.
            val token = remember { Any() }
            Box(
                Modifier
                    .fillMaxSize()
                    .background(fill.value)
                    .drawBehind {
                        compositionToken.set(token)
                        drawnArgb.set(fill.value.toArgb())
                        frames.incrementAndGet()
                    },
            )
        }
    }

    private fun simulatedLossCase(): TaoWindowTestCase {
        val probe = Probe()
        return TaoWindowTestCase(
            name = "linux graphics device loss rebuilds the renderer and keeps the scene (#1045)",
            skip = ::linuxOnly,
            paintDefaultBackground = false,
            size = DpSize(CASE_DP.dp, CASE_DP.dp),
            content = { probe.Content() },
        ) {
            val host = arrange(probe)
            checkGpuPixel(host, BEFORE)
            val screenVisible = checkPixels(probe, BEFORE, control = true)
            check(host.debugInjectContextLoss(0)) { "the loss could not be injected" }
            awaitRecovery(probe, host, RECOVERY_TIMEOUT_MILLIS)
            checkGpuPixel(host, AFTER)
            if (screenVisible) checkPixels(probe, AFTER, control = false)
        }
    }

    private fun simulatedLossWithPopupCase(): TaoWindowTestCase {
        val probe = Probe()
        val popupFrames = AtomicInteger()
        return TaoWindowTestCase(
            name = "linux graphics device loss rebuilds an open native popup layer too (#1045)",
            skip = ::linuxOnly,
            nativePopupLayers = true,
            paintDefaultBackground = false,
            size = DpSize(CASE_DP.dp, CASE_DP.dp),
            content = {
                probe.Content()
                Popup(alignment = Alignment.Center) {
                    Box(
                        Modifier
                            .size(POPUP_DP.dp)
                            .background(POPUP_FILL)
                            .drawBehind { popupFrames.incrementAndGet() },
                    )
                }
            },
        ) {
            awaitUntil("popup drawn") { popupFrames.get() > 0 }
            val host = arrange(probe)
            awaitUntil("popup layer has a context") { popupLayers().any { it.eglAttachmentForTest != 0L } }
            val layer = popupLayers().first { it.eglAttachmentForTest != 0L }
            val layerFramesBefore = layer.renderedFramesForTest

            check(host.debugInjectContextLoss(0)) { "the loss could not be injected" }
            awaitRecovery(probe, host, RECOVERY_TIMEOUT_MILLIS)
            checkGpuPixel(host, AFTER)

            awaitUntil(
                "the popup layer rendered on a rebuilt context",
                detail = { "layer frames before=$layerFramesBefore now=${layer.renderedFramesForTest}" },
            ) {
                layer.eglAttachmentForTest != 0L &&
                    NativeTaoEglBridge.nativeContextLossStatus(layer.eglAttachmentForTest) == 0 &&
                    layer.renderedFramesForTest > layerFramesBefore
            }
        }
    }

    private fun realGpuHangCase(): TaoWindowTestCase {
        val probe = Probe()
        return TaoWindowTestCase(
            name = "linux a real GPU reset is detected and recovered (#1045)",
            timeoutMillis = HANG_TIMEOUT_MILLIS + RECOVERY_TIMEOUT_MILLIS,
            skip = {
                linuxOnly() ?: if (System.getenv("NUCLEUS_TAO_DEBUG_GPU_HANG") != "1") {
                    "opt-in: NUCLEUS_TAO_DEBUG_GPU_HANG=1 hangs the GPU for real"
                } else {
                    null
                }
            },
            paintDefaultBackground = false,
            size = DpSize(CASE_DP.dp, CASE_DP.dp),
            content = { probe.Content() },
        ) {
            val host = arrange(probe)
            check(host.isRobustForTest()) { "the driver gave a plain context: a reset cannot be observed" }
            checkGpuPixel(host, BEFORE)
            val screenVisible = checkPixels(probe, BEFORE, control = true)
            check(host.debugInjectContextLoss(1)) { "the GPU hang could not be scheduled" }
            awaitRecovery(probe, host, HANG_TIMEOUT_MILLIS)
            checkGpuPixel(host, AFTER)
            if (screenVisible) checkPixels(probe, AFTER, control = false)
        }
    }

    private fun windowHost(window: TaoWindow): TaoComposeSceneHostLinux? =
        LinuxGraphicsRecovery.hostsForTest
            .filterIsInstance<TaoComposeSceneHostLinux>()
            .firstOrNull { it.isHostOf(window) }

    private fun popupLayers(): List<TaoPopupSceneLayerLinux> =
        LinuxGraphicsRecovery.hostsForTest.filterIsInstance<TaoPopupSceneLayerLinux>()

    /** Waits for the window's first frame and installs a fresh loss listener. */
    private suspend fun TaoWindowTestScope.arrange(probe: Probe): TaoComposeSceneHostLinux {
        awaitUntil("window mapped") { window.hasRealFramePx() }
        awaitUntil("first frame drawn") { probe.frames.get() > 0 }
        val host = checkNotNull(windowHost(window)) { "no Linux scene host registered for the case window" }
        System.err.println("[tao-headful] #1045 robust context: ${host.isRobustForTest()}")
        TaoApplication.resetGraphicsDeviceLoss()
        TaoApplication.onGraphicsDeviceLost { probe.results += it }
        return host
    }

    private suspend fun TaoWindowTestScope.awaitRecovery(
        probe: Probe,
        host: TaoComposeSceneHostLinux,
        timeoutMillis: Long,
    ) {
        val contextBefore = host.directContextForTest
        val token = probe.compositionToken.get()
        try {
            awaitUntil(
                "onGraphicsDeviceLost reported a recovery",
                timeoutMillis = timeoutMillis,
                detail = { "results=${probe.results}" },
            ) { probe.results.isNotEmpty() }
            check(probe.results.toList() == listOf(true)) { "expected one recovered report, got ${probe.results}" }
            val contextAfter = host.directContextForTest
            check(contextAfter != null && contextAfter !== contextBefore) {
                "the Skia context was not rebuilt (before=$contextBefore after=$contextAfter)"
            }
            check(NativeTaoEglBridge.nativeContextLossStatus(host.eglAttachmentForTest) == 0) {
                "the rebuilt context reads as lost"
            }

            // The scene keeps drawing, from the same composition, on the new context.
            val framesAtRecovery = probe.frames.get()
            probe.fill.value = AFTER
            awaitUntil(
                "frames drawn after the recovery",
                detail = { "frames at recovery=$framesAtRecovery now=${probe.frames.get()}" },
            ) { probe.drawnArgb.get() == AFTER.toArgb() && probe.frames.get() >= framesAtRecovery + 1 }
            repeat(FRAMES_AFTER_RECOVERY) { i ->
                val before = probe.frames.get()
                probe.fill.value = if (i % 2 == 0) BEFORE else AFTER
                awaitUntil("frame ${i + 1} after the recovery") { probe.frames.get() > before }
            }
            probe.fill.value = AFTER
            awaitUntil("final frame drawn") { probe.drawnArgb.get() == AFTER.toArgb() }
            check(probe.compositionToken.get() === token) { "the composition was rebuilt: its state is gone" }
            settle()
            check(probe.results.toList() == listOf(true)) { "more than one report for one loss: ${probe.results}" }
        } finally {
            TaoApplication.resetGraphicsDeviceLoss()
        }
    }

    /**
     * Reads the centre pixel the window's current GL context rendered, from
     * the GPU, on the next frame: after a rebuild, the proof that the new
     * context draws the scene rather than only that the bookkeeping moved on.
     */
    private suspend fun TaoWindowTestScope.checkGpuPixel(
        host: TaoComposeSceneHostLinux,
        expected: Color,
    ) {
        val read = AtomicReference<Int?>()
        host.pixelProbeForTest = { read.set(it) }
        // A frame is needed for the probe to run: nudge the scene without changing what it shows.
        window.requestRedraw()
        awaitUntil("a frame read back from the GPU") { read.get() != null }
        val argb = checkNotNull(read.get())
        val want = expected.toArgb()
        check(close(argb, want)) {
            "the GPU buffer's centre is #%06x, the window's colour is #%06x".format(
                argb and RGB_MASK,
                want and RGB_MASK,
            )
        }
        System.err.println("[tao-headful] #1045 GPU read-back matches #%06x".format(want and RGB_MASK))
    }

    /**
     * On an X server the AWT Robot can read, checks the window on screen. The
     * [control] read, before the loss, decides whether the screen can be read
     * at all: XWayland under GNOME returns black for an NVIDIA GL window, which
     * says nothing about the window. Returns whether the screen showed it.
     */
    private suspend fun TaoWindowTestScope.checkPixels(
        probe: Probe,
        expected: Color,
        control: Boolean,
    ): Boolean {
        if (System.getenv("WAYLAND_DISPLAY") != null || robotSkipReason() != null) {
            System.err.println("[tao-headful] #1045 screen check skipped: no X screen capture here")
            return false
        }
        check(probe.drawnArgb.get() == expected.toArgb())
        settle()
        val rect = requireNotNull(bounds()) { "window not mapped" }
        val region =
            Rectangle(
                (rect[0] + rect[2] / 2 - SAMPLE_PX / 2).toInt(),
                (rect[1] + rect[3] / 2 - SAMPLE_PX / 2).toInt(),
                SAMPLE_PX,
                SAMPLE_PX,
            )
        // Off the loop thread: Robot captures deadlock on the Tao thread on Linux (#658).
        val image = withContext(Dispatchers.IO) { HeadfulRobot.capture(region) }
        checkNotNull(image) { "screen capture failed: ${HeadfulRobot.unavailableReason}" }
        val want = expected.toArgb()
        for (y in 0 until image.height) {
            for (x in 0 until image.width) {
                val argb = image.getRGB(x, y)
                if (close(argb, want)) continue
                val found =
                    "pixel (%d,%d) is #%06x, the window's colour is #%06x"
                        .format(x, y, argb and RGB_MASK, want and RGB_MASK)
                if (control) {
                    System.err.println(
                        "[tao-headful] INCONCLUSIVE #1045 screen check: " +
                            "the capture misses the window before any loss ($found)",
                    )
                    return false
                }
                error(found)
            }
        }
        System.err.println("[tao-headful] #1045 on-screen pixels match #%06x".format(want and RGB_MASK))
        return true
    }

    private fun close(
        a: Int,
        b: Int,
    ): Boolean = listOf(16, 8, 0).all { shift -> abs((a shr shift and 0xFF) - (b shr shift and 0xFF)) <= TOLERANCE }
}
