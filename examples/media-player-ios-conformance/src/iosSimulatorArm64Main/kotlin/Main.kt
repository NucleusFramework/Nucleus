@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class, InternalMediaPlayerApi::class)

package dev.nucleusframework.mediaplayer.iosconformance

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ComposeUIViewController
import dev.nucleusframework.mediaplayer.AudioMode
import dev.nucleusframework.mediaplayer.DefaultVideoPlayerState
import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi
import dev.nucleusframework.mediaplayer.InterruptionMode
import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.mediaplayer.VideoPlayerSurface
import dev.nucleusframework.mediaplayer.avPlayer
import dev.nucleusframework.mediaplayer.conformance.Conformance
import dev.nucleusframework.mediaplayer.conformance.ConformanceHost
import dev.nucleusframework.mediaplayer.conformance.DisplayedVideo
import dev.nucleusframework.mediaplayer.conformance.PlayerConformance
import dev.nucleusframework.mediaplayer.createInstrumentedVideoPlayerState
import dev.nucleusframework.mediaplayer.sampleVideoOutput
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectBase.OverrideInit
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.toCValues
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemVideoOutput
import platform.AVFoundation.addOutput
import platform.AVFoundation.asset
import platform.AVFoundation.currentItem
import platform.AVFoundation.preferredTransform
import platform.AVFoundation.tracksWithMediaType
import platform.CoreVideo.CVPixelBufferGetBaseAddress
import platform.CoreVideo.CVPixelBufferGetBytesPerRow
import platform.CoreVideo.CVPixelBufferGetHeight
import platform.CoreVideo.CVPixelBufferGetWidth
import platform.CoreVideo.CVPixelBufferLockBaseAddress
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferUnlockBaseAddress
import platform.CoreVideo.kCVPixelBufferLock_ReadOnly
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSStringFromClass
import platform.Foundation.NSURL
import platform.Foundation.NSURLSession
import platform.Foundation.dataTaskWithURL
import platform.QuartzCore.CACurrentMediaTime
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDelegateProtocol
import platform.UIKit.UIApplicationDelegateProtocolMeta
import platform.UIKit.UIApplicationMain
import platform.UIKit.UIResponder
import platform.UIKit.UIResponderMeta
import platform.UIKit.UIScreen
import platform.UIKit.UIWindow
import platform.posix.fflush
import platform.posix.stdout
import kotlin.coroutines.resume
import kotlin.math.roundToInt

fun main(args: Array<String>) {
    memScoped {
        val argv = (arrayOf("MediaConformance") + args).map { it.cstr.ptr }.toCValues()
        UIApplicationMain(args.size + 1, argv.ptr, null, NSStringFromClass(AppDelegate))
    }
}

/** Every line the script reads: `CHECK ok|fail`, `NOTE`, `METRIC`, then `DONE failures=<n>`. */
private fun log(line: String) {
    println("[MEDIA] $line")
    fflush(stdout)
}

private val env = NSProcessInfo.processInfo.environment

class AppDelegate :
    UIResponder,
    UIApplicationDelegateProtocol {
    companion object : UIResponderMeta(), UIApplicationDelegateProtocolMeta

    @Suppress("unused")
    @OverrideInit
    constructor() : super()

    private var appWindow: UIWindow? = null
    private val runner = Runner()

    override fun application(
        application: UIApplication,
        didFinishLaunchingWithOptions: Map<Any?, *>?,
    ): Boolean {
        appWindow =
            UIWindow(frame = UIScreen.mainScreen.bounds).apply {
                rootViewController = ComposeUIViewController { runner.Content() }
                makeKeyAndVisible()
            }
        CoroutineScope(Dispatchers.Default).launch { runner.run() }
        return true
    }
}

/** One player on screen: a black slot holding its `VideoPlayerSurface`. */
private class Slot(
    val index: Int,
    val player: VideoPlayerState,
) {
    var bounds: Rect? = null

    /** Bumped to throw the surface away and compose a new one. */
    var generation by mutableIntStateOf(0)
}

/**
 * The scenarios against real `VideoPlayerSurface`s (`AVPlayerLayer`). The picture is read back from
 * the decoder: an `AVPlayerItemVideoOutput` attached to the session's item, its pixels turned
 * through the track's rotation as the layer shows them (a layer's video is not in a snapshot of
 * the app's own views).
 */
private class Runner {
    private val slots = mutableStateListOf<Slot>()
    private var nextSlot = 0
    private val fixtures = env["NUCLEUS_MEDIA_FIXTURES"] as? String ?: ""

    /** The decoder taps, one per item, attached before the item's player exists (main thread only). */
    private val taps = mutableMapOf<AVPlayerItem, Tap>()

    private class Tap(
        val output: AVPlayerItemVideoOutput,
    ) {
        var rotation: FloatArray? = null
        var last: CVPixelBufferRef? = null
    }

    private fun tap(item: AVPlayerItem) {
        val output =
            AVPlayerItemVideoOutput(
                // kCVPixelBufferPixelFormatTypeKey's value: the constant is a CFStringRef, which a
                // Kotlin map does not bridge to an NSString key.
                pixelBufferAttributes = mapOf("PixelFormatType" to kCVPixelFormatType_32BGRA),
            )
        item.addOutput(output)
        taps[item] = Tap(output)
    }

    private val host =
        object : ConformanceHost {
            override val platform: String = "ios-simulator"

            override fun fixtureUri(fixture: String): String = "$fixtures/$fixture"

            // The script's server on the Mac: the simulator shares its loopback.
            override val notFoundUri: String? = env["NUCLEUS_MEDIA_NOT_FOUND"] as? String

            override val refusedUri: String = "http://127.0.0.1:1/colors-6s.mp4"

            override fun httpFixtureUri(fixture: String): String? =
                (env["NUCLEUS_MEDIA_HTTP"] as? String)?.let { "$it/$fixture" }

            // scripts/media-fixture-server.py checks the header and switches offline on request.
            override val checksHeaders: Boolean = true

            override suspend fun setServerOffline(offline: Boolean): Boolean {
                val base = env["NUCLEUS_MEDIA_HTTP"] as? String ?: return false
                val url = NSURL.URLWithString("$base/__offline/${if (offline) 1 else 0}") ?: return false
                return suspendCancellableCoroutine { cont ->
                    NSURLSession.sharedSession
                        .dataTaskWithURL(url) { _, response, _ ->
                            cont.resume((response as? NSHTTPURLResponse)?.statusCode == 200L)
                        }.resume()
                }
            }

            override suspend fun createPlayer(): VideoPlayerState {
                val slot =
                    withContext(Dispatchers.Main) {
                        // Mixing: another app's audio must not pause the players under test.
                        val player =
                            createInstrumentedVideoPlayerState(
                                AudioMode(interruptionMode = InterruptionMode.MixWithOthers),
                            ) { item -> tap(item) } // on the main queue, before the item's player
                        Slot(nextSlot++ % MAX_SLOTS, player).also { slots += it }
                    }
                repeat(100) { if (slot.bounds == null) delay(20) }
                return slot.player
            }

            override suspend fun remount(player: VideoPlayerState): Boolean {
                val slot = withContext(Dispatchers.Main) { slots.firstOrNull { it.player === player } } ?: return false
                withContext(Dispatchers.Main) {
                    slot.bounds = null
                    slot.generation++
                }
                repeat(100) { if (slot.bounds == null) delay(20) }
                return true
            }

            override suspend fun release(player: VideoPlayerState) {
                withContext(Dispatchers.Main) {
                    slots.removeAll { it.player === player }
                    (player as? DefaultVideoPlayerState)?.avPlayer?.currentItem?.let { item ->
                        taps.remove(item)?.last?.let(::CVPixelBufferRelease)
                    }
                }
                player.dispose()
            }

            override val readBack: String = "decoder"

            override suspend fun displayedVideo(player: VideoPlayerState): DisplayedVideo? =
                withContext(Dispatchers.Main) { read(player) }
        }

    @androidx.compose.runtime.Composable
    fun Content() {
        Box(Modifier.fillMaxSize().background(Color(0xFF808080))) {
            for (slot in slots) {
                key(slot, slot.generation) {
                    Box(
                        Modifier
                            .offset((slot.index % COLUMNS * 130).dp, (60 + slot.index / COLUMNS * 100).dp)
                            .size(120.dp, 90.dp)
                            .onGloballyPositioned { slot.bounds = it.boundsInWindow() },
                    ) {
                        VideoPlayerSurface(slot.player, Modifier.fillMaxSize().background(Color.Black))
                    }
                }
            }
        }
    }

    suspend fun run() {
        delay(1_000)
        val only = (env["NUCLEUS_MEDIA_SCENARIO"] as? String).orEmpty()
        var failures = 0
        // One scenario, or every one starting with a prefix (`hls-*`).
        val selected =
            PlayerConformance.scenarios.filter {
                only.isEmpty() || it.name == only || (only.endsWith("*") && it.name.startsWith(only.dropLast(1)))
            }
        for (scenario in selected) {
            val c = Conformance(host)
            try {
                scenario.run(c)
                c.notes.forEach { log("NOTE ${scenario.name}: $it") }
                c.metrics.forEach { log("METRIC ${scenario.name} $it") }
                log("CHECK ok ${scenario.name}")
            } catch (e: AssertionError) {
                c.notes.forEach { log("NOTE ${scenario.name}: $it") }
                c.metrics.forEach { log("METRIC ${scenario.name} $it") }
                log("CHECK fail ${scenario.name}: ${e.message}")
                failures++
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                log("CHECK fail ${scenario.name}: threw $e")
                failures++
            } finally {
                c.releaseAll()
            }
        }
        log("DONE failures=$failures")
    }

    private fun read(player: VideoPlayerState): DisplayedVideo? {
        // A demuxed session (Matroska / WebM, Ogg, FLV): the frame its display layer was given last.
        (player as? DefaultVideoPlayerState)?.playback?.sampleVideoOutput?.let { output ->
            val frame = output.copyLastFrame() ?: return null
            return try {
                pixelsOf(frame, IDENTITY)
            } finally {
                CVPixelBufferRelease(frame)
            }
        }
        val av = (player as? DefaultVideoPlayerState)?.avPlayer ?: return null
        val item = av.currentItem ?: return null
        val tap = taps[item] ?: return null
        val rotation = tap.rotation ?: rotationOf(item).also { tap.rotation = it }
        val now = tap.output.itemTimeForHostTime(CACurrentMediaTime())
        if (tap.output.hasNewPixelBufferForItemTime(now)) {
            tap.output.copyPixelBufferForItemTime(now, null)?.let { fresh ->
                tap.last?.let(::CVPixelBufferRelease)
                tap.last = fresh
            }
        }
        val buffer = tap.last ?: return null
        return pixelsOf(buffer, rotation)
    }

    private fun pixelsOf(
        buffer: CVPixelBufferRef,
        rotation: FloatArray,
    ): DisplayedVideo {
        val w = CVPixelBufferGetWidth(buffer).toInt()
        val h = CVPixelBufferGetHeight(buffer).toInt()
        val stride = CVPixelBufferGetBytesPerRow(buffer).toInt()
        CVPixelBufferLockBaseAddress(buffer, kCVPixelBufferLock_ReadOnly)
        val pixels =
            try {
                val base = CVPixelBufferGetBaseAddress(buffer)!!.reinterpret<UByteVar>()
                IntArray(w * h) { i ->
                    val o = (i / w) * stride + (i % w) * 4
                    (base[o + 2].toInt() shl 16) or (base[o + 1].toInt() shl 8) or base[o].toInt()
                }
            } finally {
                CVPixelBufferUnlockBaseAddress(buffer, kCVPixelBufferLock_ReadOnly)
            }
        val m = rotation
        return DisplayedVideo { fx, fy ->
            // Displayed -> stored, as AVPlayerLayer turns the picture.
            val u = fx - 0.5f
            val v = fy - 0.5f
            val s = m[0] * u + m[1] * v + 0.5f
            val t = m[2] * u + m[3] * v + 0.5f
            pixels[(t * h).toInt().coerceIn(0, h - 1) * w + (s * w).toInt().coerceIn(0, w - 1)]
        }
    }

    /** The inverse of the video track's quarter-turn rotation, in centred normalised coordinates. */
    private fun rotationOf(item: AVPlayerItem): FloatArray {
        val track = item.asset.tracksWithMediaType(AVMediaTypeVideo).firstOrNull() as? AVAssetTrack
        val out = floatArrayOf(1f, 0f, 0f, 1f)
        track?.preferredTransform?.useContents {
            out[0] = a.roundToInt().toFloat()
            out[1] = b.roundToInt().toFloat()
            out[2] = c.roundToInt().toFloat()
            out[3] = d.roundToInt().toFloat()
        }
        return out
    }

    private companion object {
        val IDENTITY = floatArrayOf(1f, 0f, 0f, 1f)
        const val COLUMNS = 3
        const val MAX_SLOTS = 6
    }
}
