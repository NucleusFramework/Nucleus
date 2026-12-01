package dev.nucleusframework.mediaplayer.web

import dev.nucleusframework.mediaplayer.DefaultVideoPlayerState
import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.mediaplayer.conformance.Conformance
import dev.nucleusframework.mediaplayer.conformance.ConformanceHost
import dev.nucleusframework.mediaplayer.conformance.DisplayedVideo
import dev.nucleusframework.mediaplayer.conformance.PlayerConformance
import dev.nucleusframework.mediaplayer.createVideoPlayerState
import kotlinx.browser.document
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.khronos.webgl.get
import org.w3c.dom.CanvasRenderingContext2D
import org.w3c.dom.HTMLCanvasElement
import org.w3c.dom.HTMLVideoElement
import kotlin.test.Test
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes

/**
 * The conformance suite in a real browser (Chrome headless through Karma). Opt in with
 * `-PmediaWebE2e=true`: `./gradlew :media-player:wasmJsBrowserTest -PmediaWebE2e=true`.
 * The colour read-back draws the `<video>`'s current frame into a canvas: what the browser
 * decoded and would composite, not a screenshot.
 */
@OptIn(ExperimentalWasmJsInterop::class)
class WebConformanceTest {
    private val host =
        object : ConformanceHost {
            override val platform: String = "wasm-browser"

            override fun fixtureUri(fixture: String): String = "/fixtures/$fixture"

            override val notFoundUri: String = "/fixtures/not-here.mp4"

            override val refusedUri: String = "http://127.0.0.1:1/colors-6s.mp4"

            // Karma serves the fixtures over HTTP already.
            override fun httpFixtureUri(fixture: String): String = fixtureUri(fixture)

            override suspend fun createPlayer(): VideoPlayerState = createVideoPlayerState()

            // No composition here: the element lives in the session, not in a surface.
            override suspend fun remount(player: VideoPlayerState): Boolean = false

            override suspend fun release(player: VideoPlayerState) = player.dispose()

            // The browser composites the element itself; what it decoded is read through a canvas.
            override val readBack: String? = "decoder"

            override suspend fun displayedVideo(player: VideoPlayerState): DisplayedVideo? {
                val video =
                    (player as? DefaultVideoPlayerState)?.playback?.videoOutput as? HTMLVideoElement ?: return null
                if (video.videoWidth == 0 || video.readyState < 2) return null
                val w = video.videoWidth
                val h = video.videoHeight
                val canvas = document.createElement("canvas") as HTMLCanvasElement
                canvas.width = w
                canvas.height = h
                val ctx = canvas.getContext("2d") as CanvasRenderingContext2D
                ctx.drawImage(video, 0.0, 0.0)
                val d = ctx.getImageData(0.0, 0.0, w.toDouble(), h.toDouble()).data
                return DisplayedVideo { fx, fy ->
                    val x = (fx * w).toInt().coerceIn(0, w - 1)
                    val y = (fy * h).toInt().coerceIn(0, h - 1)
                    val i = (y * w + x) * 4
                    ((d[i].toInt() and 0xFF) shl 16) or ((d[i + 1].toInt() and 0xFF) shl 8) or
                        (d[i + 2].toInt() and 0xFF)
                }
            }
        }

    @Test
    fun conformance() =
        runTest(timeout = 30.minutes) {
            withContext(Dispatchers.Default) {
                val failures = mutableListOf<String>()
                for (scenario in PlayerConformance.scenarios) {
                    val c = Conformance(host)
                    try {
                        scenario.run(c)
                        println("CHECK ok ${scenario.name} ${c.notes} ${c.metrics}")
                    } catch (e: AssertionError) {
                        println("CHECK fail ${scenario.name}: ${e.message} ${c.notes} ${c.metrics}")
                        failures += "${scenario.name}: ${e.message}"
                    } finally {
                        c.releaseAll()
                    }
                }
                if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
            }
        }
}
