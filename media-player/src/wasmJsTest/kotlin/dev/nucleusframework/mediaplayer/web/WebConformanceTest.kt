package dev.nucleusframework.mediaplayer.web

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.ComposeViewport
import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.mediaplayer.VideoPlayerSurface
import dev.nucleusframework.mediaplayer.conformance.Conformance
import dev.nucleusframework.mediaplayer.conformance.ConformanceHost
import dev.nucleusframework.mediaplayer.conformance.DisplayedVideo
import dev.nucleusframework.mediaplayer.conformance.PlayerConformance
import dev.nucleusframework.mediaplayer.conformance.SystemSessionProbe
import dev.nucleusframework.mediaplayer.conformance.fittedVideo
import dev.nucleusframework.mediaplayer.createVideoPlayerState
import dev.nucleusframework.mediaplayer.session.SessionCommand
import kotlinx.browser.document
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.khronos.webgl.get
import org.w3c.dom.CanvasRenderingContext2D
import org.w3c.dom.HTMLCanvasElement
import org.w3c.dom.HTMLElement
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes

/** One player on screen; [generation] throws its surface away and composes a new one. */
private class Slot(
    val player: VideoPlayerState,
) {
    var bounds: Rect? = null
    var generation by mutableIntStateOf(0)
}

/**
 * The conformance suite in a real browser (Chrome headless through Karma). Opt in with
 * `-PmediaWebE2e=true`: `./gradlew :media-player:wasmJsBrowserTest -PmediaWebE2e=true`.
 * The players are real `VideoPlayerSurface`s in a `ComposeViewport`; the read-back is Compose's
 * own canvas (Skia keeps its drawing buffer), so it checks the frame the page shows, where it
 * shows it.
 */
@OptIn(ExperimentalWasmJsInterop::class, ExperimentalComposeUiApi::class)
class WebConformanceTest {
    private val slots = mutableStateListOf<Slot>()

    private val container: HTMLElement by lazy {
        (document.createElement("div") as HTMLElement).also {
            it.style.apply {
                position = "fixed"
                left = "0"
                top = "0"
                width = "100vw"
                height = "100vh"
            }
            document.body!!.appendChild(it)
            preserveWebGlDrawingBuffers()
            ComposeViewport(it) {
                Row {
                    slots.forEach { slot ->
                        key(slot, slot.generation) {
                            VideoPlayerSurface(
                                slot.player,
                                Modifier
                                    .size(SLOT_WIDTH_DP.dp, SLOT_HEIGHT_DP.dp)
                                    .background(Color.Black)
                                    .onGloballyPositioned { slot.bounds = it.boundsInWindow() },
                            )
                        }
                    }
                }
            }
        }
    }

    // ComposeViewport draws into a canvas somewhere under the container, behind shadow roots.
    private val canvas: HTMLCanvasElement?
        get() = findCanvas(container)

    private val host =
        object : ConformanceHost {
            override val platform: String = "wasm-browser"

            override fun fixtureUri(fixture: String): String = "/fixtures/$fixture"

            override val notFoundUri: String = "/fixtures/not-here.mp4"

            override val refusedUri: String = "http://127.0.0.1:1/colors-6s.mp4"

            // Karma serves the fixtures over HTTP already.
            override fun httpFixtureUri(fixture: String): String = fixtureUri(fixture)

            override suspend fun fixtureBytes(fixture: String): ByteArray? =
                suspendCancellableCoroutine { c ->
                    fetchLatin1(fixtureUri(fixture)) { data ->
                        c.resume(data?.let { s -> ByteArray(s.length) { s[it].code.toByte() } })
                    }
                }

            // The karma middleware's switch (karma.config.d/media-conformance.js).
            override suspend fun setServerOffline(offline: Boolean): Boolean =
                suspendCancellableCoroutine { c -> switchOffline(if (offline) "on" else "off") { c.resume(true) } }

            // karma.config.d/media-conformance.js: a middleware guards /fixtures/auth/.
            override val checksHeaders: Boolean get() = true

            // navigator.mediaSession, and the handlers media-session registered there.
            override suspend fun systemSession(): SystemSessionProbe =
                object : SystemSessionProbe {
                    override suspend fun shown(): Pair<String?, Boolean>? =
                        sessionTitle().takeIf { it.isNotEmpty() }?.let { it to (sessionPlaybackState() == "playing") }

                    override suspend fun send(command: SessionCommand) {
                        when (command) {
                            SessionCommand.Play -> sessionAction("play", 0.0)
                            SessionCommand.Pause -> sessionAction("pause", 0.0)
                            SessionCommand.Next -> sessionAction("nexttrack", 0.0)
                            SessionCommand.Previous -> sessionAction("previoustrack", 0.0)
                            is SessionCommand.SeekTo -> sessionAction("seekto", command.positionMs / 1000.0)
                            else -> Unit
                        }
                    }
                }

            override suspend fun createPlayer(): VideoPlayerState {
                container
                val p = createVideoPlayerState()
                slots += Slot(p)
                return p
            }

            override suspend fun remount(player: VideoPlayerState): Boolean {
                val slot = slots.firstOrNull { it.player === player } ?: return false
                slot.generation++
                delay(REMOUNT_SETTLE_MS)
                return true
            }

            override suspend fun release(player: VideoPlayerState) {
                slots.removeAll { it.player === player }
                player.dispose()
            }

            override val readBack: String? = "screen"

            override suspend fun displayedVideo(player: VideoPlayerState): DisplayedVideo? {
                val slot = slots.firstOrNull { it.player === player } ?: return null
                val bounds = slot.bounds ?: return null
                val source = canvas ?: return null
                if (!player.hasMedia || bounds.width < 1f || source.width == 0) return null
                // Compose's window coordinates are the canvas's pixels.
                val x = bounds.left.roundToInt()
                val y = bounds.top.roundToInt()
                val w = bounds.width.roundToInt()
                val h = bounds.height.roundToInt()
                val copy = document.createElement("canvas") as HTMLCanvasElement
                copy.width = w
                copy.height = h
                val ctx = copy.getContext("2d") as CanvasRenderingContext2D
                ctx.drawImage(
                    source,
                    x.toDouble(),
                    y.toDouble(),
                    w.toDouble(),
                    h.toDouble(),
                    0.0,
                    0.0,
                    w.toDouble(),
                    h.toDouble(),
                )
                val d = ctx.getImageData(0.0, 0.0, w.toDouble(), h.toDouble()).data
                return fittedVideo(w, h, player.aspectRatio) { px, py ->
                    val i = (py * w + px) * 4
                    ((d[i].toInt() and 0xFF) shl 16) or ((d[i + 1].toInt() and 0xFF) shl 8) or
                        (d[i + 2].toInt() and 0xFF)
                }
            }
        }

    @Test
    fun conformance() =
        runTest(timeout = 30.minutes) {
            withContext(Dispatchers.Default) {
                // Comma-separated name prefixes; empty runs every scenario.
                val only = scenarioFilter().split(',').filter { it.isNotBlank() }
                val failures = mutableListOf<String>()
                val selected =
                    PlayerConformance.scenarios.filter { s ->
                        only.isEmpty() ||
                            only.any { s.name.startsWith(it) }
                    }
                for (scenario in selected) {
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

/** `-PmediaScenario` (a name prefix), passed by the build through Karma's client config. */
private fun scenarioFilter(): String = js("(globalThis.__karma__ && globalThis.__karma__.config.mediaScenario) || ''")

/**
 * Makes every WebGL context keep its drawing buffer once presented, so the read-back can copy
 * the frame on screen with `drawImage` (it reads a cleared buffer otherwise). Rendering is the
 * same; only the buffer's lifetime changes.
 */
private fun preserveWebGlDrawingBuffers(): Unit =
    js(
        """(function () {
            var original = HTMLCanvasElement.prototype.getContext;
            HTMLCanvasElement.prototype.getContext = function (type, attributes) {
                if (type === 'webgl' || type === 'webgl2' || type === 'experimental-webgl') {
                    attributes = Object.assign({}, attributes || {}, { preserveDrawingBuffer: true });
                }
                return original.call(this, type, attributes);
            };
        })()""",
    )

private fun sessionTitle(): String =
    js("(navigator.mediaSession && navigator.mediaSession.metadata && navigator.mediaSession.metadata.title) || ''")

private fun sessionPlaybackState(): String =
    js("(navigator.mediaSession && navigator.mediaSession.playbackState) || ''")

@Suppress("UnusedParameter") // read by the JavaScript body
private fun sessionAction(
    action: String,
    seekTime: Double,
): Unit =
    js(
        "(globalThis.__nucleusMediaSession && globalThis.__nucleusMediaSession[action]) && " +
            "globalThis.__nucleusMediaSession[action]({ action: action, seekTime: seekTime })",
    )

/** The first canvas under [root], looking into shadow roots. */
private fun findCanvas(root: HTMLElement): HTMLCanvasElement? =
    js(
        """(function () {
            var stack = [root];
            while (stack.length) {
                var n = stack.pop();
                if (n.tagName === 'CANVAS') return n;
                if (n.shadowRoot) stack.push(n.shadowRoot);
                for (var i = 0; i < n.children.length; i++) stack.push(n.children[i]);
            }
            return null;
        })()""",
    )

private const val SLOT_WIDTH_DP = 240
private const val SLOT_HEIGHT_DP = 180
private const val REMOUNT_SETTLE_MS = 300L

@Suppress("UnusedParameter") // read by the JavaScript body
private fun switchOffline(
    state: String,
    done: () -> Unit,
): Unit = js("fetch('/fixtures/__offline/' + state).then(function () { done(); }, function () { done(); })")

/** [url]'s body as one char per byte, or null. */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun fetchLatin1(
    url: String,
    done: (String?) -> Unit,
): Unit =
    js(
        """fetch(url).then(function (r) { return r.ok ? r.arrayBuffer() : null; }).then(function (b) {
            if (!b) { done(null); return; }
            var a = new Uint8Array(b), s = '';
            for (var i = 0; i < a.length; i += 8192) s += String.fromCharCode.apply(null, a.subarray(i, i + 8192));
            done(s);
        }, function () { done(null); })""",
    )
