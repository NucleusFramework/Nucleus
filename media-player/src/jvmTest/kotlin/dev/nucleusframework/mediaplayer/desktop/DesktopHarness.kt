package dev.nucleusframework.mediaplayer.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.rememberWindowState
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import dev.nucleusframework.application.Window
import dev.nucleusframework.application.nucleusApplication
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.mediaplayer.VideoPlayerSurface
import dev.nucleusframework.mediaplayer.conformance.ConformanceHost
import dev.nucleusframework.mediaplayer.conformance.DisplayedVideo
import dev.nucleusframework.mediaplayer.conformance.fittedVideo
import dev.nucleusframework.mediaplayer.createVideoPlayerState
import dev.nucleusframework.screencapture.CaptureRegion
import dev.nucleusframework.screencapture.ScreenCapture
import dev.nucleusframework.screencapture.ScreenImage
import dev.nucleusframework.window.tao.LocalTaoWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** One player on screen: a 320×240 dp black slot holding its `VideoPlayerSurface`. */
internal class Slot(
    val index: Int,
    val player: VideoPlayerState,
) {
    @Volatile var bounds: Rect? = null

    /** Bumped to throw the surface away and compose a new one. */
    var generation by mutableIntStateOf(0)
    var blur by mutableStateOf(false)
    var contentScale by mutableStateOf(ContentScale.Fit)
}

/**
 * The desktop side of the conformance suite and the torture: a real `nucleusApplication` with one
 * always-on-top window whose slots show the players, read back through `screen-capture`.
 */
internal class DesktopHarness(
    private val fixtures: File,
    private val http: FixtureServer,
) : ConformanceHost {
    val window = AtomicLong(0)
    val slots = mutableStateListOf<Slot>()
    private val nextSlot = AtomicInteger(0)

    override val platform: String = Platform.Current.name.lowercase()

    override fun fixtureUri(fixture: String): String = File(fixtures, fixture).absolutePath

    override val notFoundUri: String get() = "${http.baseUrl}/missing/not-here.mp4"

    // Port 1 is reserved and closed: the connection is refused at once.
    override val refusedUri: String = "http://127.0.0.1:1/colors-6s.mp4"

    fun httpUri(fixture: String): String = "${http.baseUrl}/$fixture"

    override fun httpFixtureUri(fixture: String): String = httpUri(fixture)

    override suspend fun fixtureBytes(fixture: String): ByteArray = File(fixtures, fixture).readBytes()

    override val simulatedMissingCodecs: Set<String> =
        System
            .getenv("NUCLEUS_MEDIA_MISSING_CODECS")
            .orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    override suspend fun setServerOffline(offline: Boolean): Boolean {
        http.offline = offline
        return true
    }

    override val checksHeaders: Boolean get() = true

    /** Makes the fixture server stop sending after [bytes] per response (`Long.MAX_VALUE` = never). */
    fun httpStall(bytes: Long) {
        http.stallAfterBytes = bytes
    }

    @Volatile private var exit: (() -> Unit)? = null

    /** Closes the application as its window's close button would. */
    suspend fun exitApplication() {
        withContext(Dispatchers.Main) { exit?.invoke() }
    }

    override suspend fun createPlayer(): VideoPlayerState {
        val player = createVideoPlayerState()
        val slot = Slot(nextSlot.getAndIncrement() % MAX_SLOTS, player)
        withContext(Dispatchers.Main) { slots += slot }
        val start = System.nanoTime()
        while (slot.bounds == null && System.nanoTime() - start < 5_000_000_000L) delay(20)
        return player
    }

    override suspend fun remount(player: VideoPlayerState): Boolean {
        val slot = withContext(Dispatchers.Main) { slots.firstOrNull { it.player === player } } ?: return false
        withContext(Dispatchers.Main) {
            slot.bounds = null
            slot.generation++
        }
        val start = System.nanoTime()
        while (slot.bounds == null && System.nanoTime() - start < 5_000_000_000L) delay(20)
        return true
    }

    fun slotOf(player: VideoPlayerState): Slot? = slots.firstOrNull { it.player === player }

    override suspend fun release(player: VideoPlayerState) {
        withContext(Dispatchers.Main) { slots.removeAll { it.player === player } }
        player.dispose()
    }

    override val readBack: String? = "screen"

    override suspend fun displayedVideo(player: VideoPlayerState): DisplayedVideo? {
        val slot = withContext(Dispatchers.Main) { slots.firstOrNull { it.player === player } } ?: return null
        val b = slot.bounds ?: return null
        return withContext(Dispatchers.IO) {
            captureClient(b.left.toInt(), b.top.toInt(), b.width.toInt(), b.height.toInt())
        }?.let { image ->
            System.getenv("NUCLEUS_MEDIA_DUMP")?.let { dir -> dump(image, File(dir)) }
            fittedVideo(image.width, image.height, player.aspectRatio) { px, py -> image.pixelAt(px, py) }
        }
    }

    private val dumps = AtomicInteger()

    /** Debugging aid: every read-back as a PNG in [dir] (`NUCLEUS_MEDIA_DUMP`). */
    private fun dump(
        image: ScreenImage,
        dir: File,
    ) {
        dir.mkdirs()
        val out = java.awt.image.BufferedImage(image.width, image.height, java.awt.image.BufferedImage.TYPE_INT_RGB)
        for (y in 0 until image.height) for (x in 0 until image.width) out.setRGB(x, y, image.pixelAt(x, y))
        javax.imageio.ImageIO.write(out, "png", File(dir, "%04d.png".format(dumps.incrementAndGet())))
    }

    /** Pixels just outside [player]'s slot (below, right), in screen colour. */
    suspend fun pixelAroundSlot(player: VideoPlayerState): List<Int> {
        val b = withContext(Dispatchers.Main) { slotOf(player)?.bounds } ?: return emptyList()
        val points =
            listOf(
                // Below and right: the first slot's top and left edges are the window's own.
                b.center.x to b.bottom + 4,
                b.right + 4 to b.center.y,
            )
        return points.mapNotNull { (x, y) ->
            withContext(Dispatchers.IO) { captureClient(x.toInt(), y.toInt(), 1, 1) }?.pixelAt(0, 0)?.and(0xFFFFFF)
        }
    }

    /** The root composable's size in pixels, to place the content inside a window capture (macOS). */
    @Volatile private var rootSize: IntSize? = null

    @Volatile private var captureWindowId = 0L

    /**
     * A region of the window's content, in Compose pixels: read from the screen on Windows, from a
     * capture of the window itself on macOS (its own pixels, whatever covers it; no screen
     * recording permission for one's own windows) and on Linux (X11's XComposite: the runner
     * starts the harness on X11, XWayland under a Wayland session, where a window can be read).
     */
    private fun captureClient(
        x: Int,
        y: Int,
        w: Int,
        h: Int,
    ): ScreenImage? =
        when (Platform.Current) {
            Platform.Windows -> toScreen(x, y)?.let { (sx, sy) -> capture(sx, sy, w, h) }
            Platform.MacOS, Platform.Linux -> {
                val id =
                    captureWindowId.takeIf { it != 0L }
                        ?: ScreenCapture
                            .windows()
                            .firstOrNull { it.pid == ProcessHandle.current().pid() && it.title == WINDOW_TITLE }
                            ?.id
                            ?.also { captureWindowId = it }
                val root = rootSize
                if (id == null || root == null) {
                    null
                } else {
                    val image = ScreenCapture.captureWindow(id)
                    // The content sits at the bottom of the window, under the title bar if any.
                    val left = (image.width - root.width) / 2
                    val top = image.height - root.height
                    val region = CaptureRegion(left + x, top + y, w, h)
                    if (region.x < 0 || region.y < 0 || region.x + w > image.width || region.y + h > image.height) {
                        null
                    } else {
                        image.crop(region)
                    }
                }
            }
            else -> null
        }

    /** Window client pixels to screen pixels (Windows). */
    private fun toScreen(
        x: Int,
        y: Int,
    ): Pair<Int, Int>? {
        val p = Win32.Point()
        p.x = x
        p.y = y
        if (!Win32.user32.ClientToScreen(Pointer(window.get()), p)) return null
        return p.x to p.y
    }

    private fun capture(
        x: Int,
        y: Int,
        w: Int,
        h: Int,
    ): ScreenImage? {
        val display =
            ScreenCapture.displays().firstOrNull {
                val r = it.bounds ?: return@firstOrNull false
                x >= r.x && y >= r.y && x < r.x + r.width && y < r.y + r.height
            } ?: return null
        val origin = display.bounds ?: return null
        return ScreenCapture.captureDisplay(display, CaptureRegion(x - origin.x, y - origin.y, w, h))
    }

    /** Runs the window until [driver] returns, then exits the process with its result. */
    fun run(driver: suspend DesktopHarness.() -> Int) {
        Thread({
            val failures =
                try {
                    val start = System.nanoTime()
                    while (window.get() == 0L && System.nanoTime() - start < 20_000_000_000L) Thread.sleep(50)
                    check(window.get() != 0L) { "the Tao window never came up" }
                    Thread.sleep(500)
                    kotlinx.coroutines.runBlocking { driver() }
                } catch (t: Throwable) {
                    println("CHECK fail harness: ${t.stackTraceToString().lines().take(10).joinToString(" | ")}")
                    1
                }
            println("DONE failures=$failures")
            System.out.flush()
            Runtime.getRuntime().halt(failures)
        }, "media-harness").apply {
            isDaemon = true
            start()
        }
        nucleusApplication(enableSingleInstance = false) {
            exit = ::exitApplication
            Window(
                onCloseRequest = ::exitApplication,
                title = WINDOW_TITLE,
                state = rememberWindowState(size = DpSize(1080.dp, 820.dp)),
                alwaysOnTop = true,
            ) {
                // Linux has no native handle to give (0): any non-zero value says the window is up.
                LocalTaoWindow.current?.let { window.set(it.nativeHandle.takeIf { h -> h != 0L } ?: 1L) }
                Box(
                    Modifier.fillMaxSize().background(Color(0xFF808080)).onGloballyPositioned {
                        rootSize = it.size
                    },
                ) {
                    for (slot in slots) {
                        key(slot, slot.generation) {
                            Box(
                                Modifier
                                    .offset((slot.index % COLUMNS * 340).dp, (slot.index / COLUMNS * 260).dp)
                                    .size(320.dp, 240.dp)
                                    .onGloballyPositioned { slot.bounds = it.boundsInWindow() },
                            ) {
                                VideoPlayerSurface(
                                    slot.player,
                                    Modifier
                                        .fillMaxSize()
                                        .background(
                                            Color.Black,
                                        ).then(if (slot.blur) Modifier.blur(8.dp) else Modifier),
                                    contentScale = slot.contentScale,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val COLUMNS = 3
        const val MAX_SLOTS = 9
        const val WINDOW_TITLE = "Media player harness"
    }
}

internal object Win32 {
    @Suppress("FunctionName")
    interface User32 : StdCallLibrary {
        fun ClientToScreen(
            hwnd: Pointer,
            point: Point,
        ): Boolean
    }

    @Structure.FieldOrder("x", "y")
    class Point : Structure() {
        @JvmField var x: Int = 0

        @JvmField var y: Int = 0
    }

    val user32: User32 by lazy { Native.load("user32", User32::class.java, W32APIOptions.DEFAULT_OPTIONS) }
}
