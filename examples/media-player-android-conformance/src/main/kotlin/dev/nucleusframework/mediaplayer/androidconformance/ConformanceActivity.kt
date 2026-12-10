package dev.nucleusframework.mediaplayer.androidconformance

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.PixelCopy
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import dev.nucleusframework.mediaplayer.AudioMode
import dev.nucleusframework.mediaplayer.InterruptionMode
import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.mediaplayer.VideoPlayerSurface
import dev.nucleusframework.mediaplayer.conformance.Conformance
import dev.nucleusframework.mediaplayer.conformance.ConformanceHost
import dev.nucleusframework.mediaplayer.conformance.DisplayedVideo
import dev.nucleusframework.mediaplayer.conformance.PlayerConformance
import dev.nucleusframework.mediaplayer.conformance.SystemSessionProbe
import dev.nucleusframework.mediaplayer.conformance.fittedVideo
import dev.nucleusframework.mediaplayer.conformance.isFixture
import dev.nucleusframework.mediaplayer.createVideoPlayerState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import androidx.compose.ui.geometry.Rect as ComposeRect

private const val TAG = "MediaConformance"

/** Runs [PlayerConformance] on this device: every scenario, or the one named by `--es scenario` (a trailing `*` matches a prefix). */
class ConformanceActivity : ComponentActivity() {
    private class Slot(
        val index: Int,
        val player: VideoPlayerState,
    ) {
        @Volatile var bounds: ComposeRect? = null

        /** Bumped to throw the surface away and compose a new one. */
        var generation by mutableIntStateOf(0)
    }

    private val slots = mutableStateListOf<Slot>()
    private var nextSlot = 0
    private lateinit var fixtures: File
    private lateinit var server: FixtureHttpServer
    private val copyThread = HandlerThread("pixel-copy").apply { start() }

    private val host =
        object : ConformanceHost {
            override val platform: String = "android-${android.os.Build.VERSION.SDK_INT}"

            override fun fixtureUri(fixture: String): String = File(fixtures, fixture).absolutePath

            override val notFoundUri: String get() = "${server.baseUrl}/missing/not-here.mp4"

            override val refusedUri: String = "http://127.0.0.1:1/colors-6s.mp4"

            override fun httpFixtureUri(fixture: String): String = "${server.baseUrl}/$fixture"

            override suspend fun fixtureBytes(fixture: String): ByteArray = File(fixtures, fixture).readBytes()

            override suspend fun setServerOffline(offline: Boolean): Boolean {
                server.offline = offline
                return true
            }

            override val checksHeaders: Boolean get() = true

            // A Media3 MediaController connected to the app's session service, as the
            // notification and the lock screen are.
            @androidx.annotation.OptIn(UnstableApi::class)
            override suspend fun systemSession(): SystemSessionProbe? = sessionProbe(this@ConformanceActivity)

            override suspend fun createPlayer(): VideoPlayerState =
                withContext(Dispatchers.Main) {
                    // Mixing: another app's audio must not pause the players under test (no audio focus).
                    val slot =
                        Slot(
                            nextSlot++ % MAX_SLOTS,
                            createVideoPlayerState(AudioMode(interruptionMode = InterruptionMode.MixWithOthers)),
                        )
                    slots += slot
                    slot
                }.also { slot ->
                    repeat(100) { if (slot.bounds == null) delay(20) }
                }.player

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
                withContext(Dispatchers.Main) { slots.removeAll { it.player === player } }
                player.dispose()
            }

            override val readBack: String? = "screen"

            override suspend fun displayedVideo(player: VideoPlayerState): DisplayedVideo? {
                val b =
                    withContext(Dispatchers.Main) { slots.firstOrNull { it.player === player }?.bounds } ?: return null
                val rect = Rect(b.left.toInt(), b.top.toInt(), b.right.toInt(), b.bottom.toInt())
                if (rect.isEmpty) return null
                val bitmap = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888)
                // PixelCopy reads what SurfaceFlinger composed, TextureView/SurfaceView content included.
                val ok =
                    suspendCancellableCoroutine { c ->
                        PixelCopy.request(
                            window,
                            rect,
                            bitmap,
                            { r -> c.resume(r == PixelCopy.SUCCESS) },
                            Handler(copyThread.looper),
                        )
                    }
                if (!ok) return null
                return fittedVideo(bitmap.width, bitmap.height, player.aspectRatio) { x, y -> bitmap.getPixel(x, y) }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fixtures = File(filesDir, "fixtures").apply { mkdirs() }
        assets.list("")?.filter(::isFixture)?.forEach { copyAsset(it, fixtures) }
        server = FixtureHttpServer(fixtures)
        setContent {
            Box(Modifier.fillMaxSize().background(Color(0xFF808080))) {
                for (slot in slots) {
                    key(slot, slot.generation) {
                        Box(
                            Modifier
                                .offset((slot.index % COLUMNS * 250).dp, (slot.index / COLUMNS * 190).dp)
                                .size(240.dp, 180.dp)
                                .onGloballyPositioned { slot.bounds = it.boundsInWindow() },
                        ) {
                            VideoPlayerSurface(slot.player, Modifier.fillMaxSize().background(Color.Black))
                        }
                    }
                }
            }
        }
        val only = intent.getStringExtra("scenario")
        lifecycleScope.launch(Dispatchers.Default) {
            delay(1_000)
            var failures = 0
            for (scenario in PlayerConformance.scenarios.filter {
                only == null ||
                    it.name == only ||
                    (only.endsWith("*") && it.name.startsWith(only.dropLast(1)))
            }) {
                val c = Conformance(host)
                try {
                    scenario.run(c)
                    c.notes.forEach { Log.i(TAG, "NOTE ${scenario.name}: $it") }
                    c.metrics.forEach { Log.i(TAG, "METRIC ${scenario.name} $it") }
                    Log.i(TAG, "CHECK ok ${scenario.name}")
                } catch (e: AssertionError) {
                    c.notes.forEach { Log.i(TAG, "NOTE ${scenario.name}: $it") }
                    c.metrics.forEach { Log.i(TAG, "METRIC ${scenario.name} $it") }
                    Log.i(TAG, "CHECK fail ${scenario.name}: ${e.message}")
                    failures++
                } catch (e: Exception) {
                    Log.i(TAG, "CHECK fail ${scenario.name}: threw $e")
                    failures++
                } finally {
                    c.releaseAll()
                }
            }
            Log.i(TAG, "DONE failures=$failures")
        }
    }

    override fun onDestroy() {
        server.close()
        copyThread.quitSafely()
        super.onDestroy()
    }

    private companion object {
        const val COLUMNS = 3

        // One row: a landscape phone is about 360 dp tall, a second row would be off screen.
        const val MAX_SLOTS = 3
    }
}

/** Copies the asset [name] (a file, or a directory such as a Smooth Streaming `.ism`) into [to]. */
private fun ComponentActivity.copyAsset(
    name: String,
    to: File,
) {
    val children = assets.list(name).orEmpty()
    if (children.isEmpty()) {
        val target = File(to, name).apply { parentFile?.mkdirs() }
        assets.open(name).use { input -> target.outputStream().use { input.copyTo(it) } }
    } else {
        children.forEach { copyAsset("$name/$it", to) }
    }
}
