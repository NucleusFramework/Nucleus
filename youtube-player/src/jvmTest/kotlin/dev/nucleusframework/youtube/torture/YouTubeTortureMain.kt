package dev.nucleusframework.youtube.torture

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import dev.nucleusframework.application.DecoratedWindow
import dev.nucleusframework.application.nucleusApplication
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.window.tao.LocalTaoWindow
import dev.nucleusframework.youtube.YouTubePlaybackState
import dev.nucleusframework.youtube.YouTubePlayerOptions
import dev.nucleusframework.youtube.YouTubePlayerState
import dev.nucleusframework.youtube.YouTubePlayerSurface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.random.Random

/*
 * Child JVM of YouTubeTortureTest: a real nucleusApplication whose window hosts
 * YouTubePlayerSurfaces, driven from a side thread. Prints `CHECK ok|fail <what>` and `DONE`.
 * Args: `<scenario> <seed> [iterations]`.
 */

/** Big Buck Bunny, 10 min: room for seeks. */
private const val LONG = "aqz-KE-bpKQ"

/** The IFrame API documentation's own sample video. */
private const val SAMPLE = "M7lc1UVf-VE"

/** "Me at the zoo", 19 s: reaches its end quickly. */
private const val SHORT = "jNQXAC9IVRw"

// The IFrame API's YT.PlayerState values.
private const val UNSTARTED = -1
private const val ENDED = 0
private const val PLAYING = 1
private const val PAUSED = 2
private const val CUED = 5

private val failures = AtomicInteger()

private fun check(
    ok: Boolean,
    what: String,
) {
    if (!ok) failures.incrementAndGet()
    println("CHECK ${if (ok) "ok" else "fail"} $what")
    System.out.flush()
}

private fun log(what: String) {
    println("LOG $what")
    System.out.flush()
}

private fun waitFor(
    timeoutMs: Long,
    probe: () -> Boolean,
): Boolean {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000
    while (System.nanoTime() < deadline) {
        if (runCatching(probe).getOrDefault(false)) return true
        Thread.sleep(50)
    }
    return runCatching(probe).getOrDefault(false)
}

private fun <T> onMain(block: () -> T): T = runBlocking(Dispatchers.Main) { block() }

/** What the YouTube player itself reports (the page's `snapshot()`). */
private data class Snap(
    val ready: Boolean,
    val state: Int,
    val time: Double,
    val duration: Double,
    val volume: Int,
    val muted: Boolean,
    val rate: Double,
    val id: String?,
)

private class Slot(
    val state: YouTubePlayerState,
    x: Int,
    y: Int,
    val w: Int = 480,
    val h: Int = 270,
    /** A Compose button over the bottom middle of the player, counting its clicks. */
    val overlay: Boolean = false,
) {
    var x by mutableStateOf(x)
    var y by mutableStateOf(y)
    var shown by mutableStateOf(true)
    var options by mutableStateOf(YouTubePlayerOptions())
    val overlayClicks = AtomicInteger()

    // Window pixels, written on layout.
    @Volatile var px = IntArray(4) { -1 }

    @Volatile var overlayCenter = IntArray(2) { -1 }
}

private class Harness {
    val slots = mutableStateListOf<Slot>()
    val window = AtomicReference(0L)

    fun add(slot: Slot): Slot = slot.also { onMain { slots += it } }

    fun remove(slot: Slot) {
        onMain { slots.remove(slot) }
    }

    fun snapshot(slot: Slot): Snap? {
        val latch = CountDownLatch(1)
        val out = AtomicReference<String?>()
        onMain {
            val sent =
                slot.state.evaluate("window.nucleusYouTube ? window.nucleusYouTube.snapshot() : null") {
                    out.set(it)
                    latch.countDown()
                }
            if (!sent) latch.countDown()
        }
        latch.await(5, TimeUnit.SECONDS)
        return out.get()?.let(::parseSnap)
    }

    /** The player is up: the state says so and so does the page. */
    fun ready(
        slot: Slot,
        timeoutMs: Long = 45_000,
    ): Boolean = waitFor(timeoutMs) { onMain { slot.state.isReady } && snapshot(slot)?.ready == true }

    /** Waits until the page reports a snapshot matching [predicate]; returns the last one seen. */
    fun until(
        slot: Slot,
        timeoutMs: Long,
        predicate: (Snap) -> Boolean,
    ): Pair<Boolean, Snap?> {
        var last: Snap? = null
        val ok =
            waitFor(timeoutMs) {
                last = snapshot(slot)
                last?.let(predicate) == true
            }
        return ok to last
    }

    fun playing(
        slot: Slot,
        timeoutMs: Long = 25_000,
    ): Pair<Boolean, Snap?> = until(slot, timeoutMs) { it.state == PLAYING && it.time > 0.2 }
}

/** The engine hands back the script's string result JSON-encoded (a string literal). */
private fun parseSnap(raw: String): Snap? {
    val element = runCatching { Json.parseToJsonElement(raw) }.getOrNull() ?: return null
    val text = (element as? JsonPrimitive)?.takeIf { it.isString }?.content
    val json = (if (text != null) runCatching { Json.parseToJsonElement(text) }.getOrNull() else element) as? JsonObject
    json ?: return null

    fun num(key: String) = (json[key] as? JsonPrimitive)?.doubleOrNull
    return Snap(
        ready = (json["ready"] as? JsonPrimitive)?.booleanOrNull == true,
        state = (json["s"] as? JsonPrimitive)?.intOrNull ?: Int.MIN_VALUE,
        time = num("t") ?: -1.0,
        duration = num("d") ?: -1.0,
        volume = num("v")?.toInt() ?: -1,
        muted = (json["m"] as? JsonPrimitive)?.booleanOrNull == true,
        rate = num("r") ?: -1.0,
        id = (json["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
    )
}

fun main(args: Array<String>) {
    val scenario = args[0]
    val random = Random(args.getOrNull(1)?.toLongOrNull() ?: 1L)
    val iterations = args.getOrNull(2)?.toIntOrNull() ?: 12
    val h = Harness()

    Thread({
        try {
            check(waitFor(20_000) { h.window.get() != 0L }, "the Tao window came up")
            when (scenario) {
                "controls" -> controls(h)
                "before-ready" -> beforeReady(h, random)
                "storm" -> storm(h, random, iterations)
                "remount" -> remount(h, random, iterations)
                "options" -> options(h)
                "errors" -> errors(h)
                "ended" -> ended(h)
                "multi" -> multi(h)
                "lifecycle" -> lifecycle(h, random, iterations)
                "input" -> input(h)
                else -> check(false, "unknown scenario $scenario")
            }
        } catch (t: Throwable) {
            check(false, "driver threw ${t.stackTraceToString().lines().take(12).joinToString(" | ")}")
        }
        println("DONE failures=${failures.get()}")
        System.out.flush()
        Runtime.getRuntime().halt(failures.get())
    }, "youtube-torture").apply {
        isDaemon = true
        start()
    }

    nucleusApplication(enableSingleInstance = false) {
        DecoratedWindow(
            onCloseRequest = ::exitApplication,
            title = "YouTube torture",
            state =
                androidx.compose.ui.window
                    .rememberWindowState(size = DpSize(1100.dp, 820.dp)),
            alwaysOnTop = true,
        ) {
            val tao = LocalTaoWindow.current
            if (tao !=
                null
            ) {
                h.window.set(tao.nativeHandle.takeIf { it != 0L } ?: (System.identityHashCode(tao).toLong() or 1L))
            }
            Box(Modifier.fillMaxSize().background(Color(0xFF202020))) {
                for (slot in h.slots.filter { it.shown }) {
                    key(slot) { SlotView(slot) }
                }
            }
        }
    }
}

@Composable
private fun SlotView(slot: Slot) {
    YouTubePlayerSurface(
        state = slot.state,
        options = slot.options,
        modifier =
            Modifier
                .offset(slot.x.dp, slot.y.dp)
                .size(slot.w.dp, slot.h.dp)
                .onGloballyPositioned {
                    val p = it.positionInWindow()
                    slot.px = intArrayOf(p.x.toInt(), p.y.toInt(), it.size.width, it.size.height)
                },
    ) {
        if (slot.overlay) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                Box(
                    Modifier
                        .offset(y = (-90).dp)
                        .size(64.dp)
                        .background(Color(0xFF7E57C2))
                        .clickable { slot.overlayClicks.incrementAndGet() }
                        .onGloballyPositioned {
                            val p = it.positionInWindow()
                            slot.overlayCenter =
                                intArrayOf((p.x + it.size.width / 2).toInt(), (p.y + it.size.height / 2).toInt())
                        },
                )
            }
        }
    }
}

// Scenarios -----------------------------------------------------------------------------------

private fun controls(h: Harness) {
    val slot = h.add(Slot(YouTubePlayerState(SAMPLE), 20, 20, 640, 360))
    val state = slot.state
    check(h.ready(slot), "the player comes up")
    val (cued, first) = h.until(slot, 15_000) { it.id == SAMPLE && it.state in setOf(CUED, UNSTARTED) }
    check(cued, "the initial video is cued, not played ($first)")
    Thread.sleep(1500)
    check(h.snapshot(slot)?.state != PLAYING, "and does not start on its own")

    onMain { state.play() }
    val (plays, playing) = h.playing(slot)
    check(plays, "play() plays ($playing)")
    check(waitFor(3000) { onMain { state.isPlaying } }, "the state says it plays")
    val a = h.snapshot(slot)?.time ?: -1.0
    Thread.sleep(2000)
    val b = h.snapshot(slot)?.time ?: -1.0
    check(b - a in 1.0..4.0, "time moves while playing ($a -> $b)")
    check(
        waitFor(2000) { abs(onMain { state.currentTime } - (h.snapshot(slot)?.time ?: -9.0)) < 1.0 },
        "currentTime follows the player (${onMain { state.currentTime }} vs ${h.snapshot(slot)?.time})",
    )

    onMain { state.pause() }
    val (paused, p) = h.until(slot, 10_000) { it.state == PAUSED }
    check(paused, "pause() pauses ($p)")
    val t1 = h.snapshot(slot)?.time ?: -1.0
    Thread.sleep(1500)
    val t2 = h.snapshot(slot)?.time ?: -2.0
    check(abs(t2 - t1) < 0.3, "time stands still while paused ($t1 -> $t2)")
    check(waitFor(3000) { onMain { state.playbackState } == YouTubePlaybackState.PAUSED }, "the state says PAUSED")

    onMain { state.seekTo(45.0) }
    val (seeked, s) = h.until(slot, 10_000) { it.time in 44.0..47.0 }
    check(seeked, "seekTo(45) moves the player ($s)")
    check(abs(onMain { state.currentTime } - 45.0) < 2.0, "and the state (${onMain { state.currentTime }})")

    onMain { state.volume = 0.3f }
    check(h.until(slot, 5000) { it.volume == 30 }.first, "volume 0.3 is the player's 30")
    onMain { state.isMuted = true }
    check(h.until(slot, 5000) { it.muted }.first, "isMuted mutes the player")
    onMain { state.isMuted = false }
    check(h.until(slot, 5000) { !it.muted }.first, "and unmutes it")

    for (rate in listOf(1.5f, 0.25f, 2f, 1f)) {
        onMain { state.playbackSpeed = rate }
        val (applied, r) = h.until(slot, 5000) { abs(it.rate - rate) < 0.01 }
        check(applied, "playbackSpeed $rate reaches the player (${r?.rate})")
        check(waitFor(3000) { abs(onMain { state.playbackSpeed } - rate) < 0.01 }, "and the state keeps it")
    }

    onMain { state.play() }
    check(h.playing(slot).first, "play() again")
    onMain { state.togglePlayPause() }
    check(h.until(slot, 10_000) { it.state == PAUSED }.first, "togglePlayPause pauses")
    onMain { state.togglePlayPause() }
    check(h.playing(slot).first, "togglePlayPause plays")

    onMain { state.stop() }
    check(h.until(slot, 10_000) { it.state != PLAYING }.first, "stop() stops")
    check(waitFor(3000) { !onMain { state.isPlaying } }, "and the state says so")

    onMain { state.load(SHORT) }
    val (loaded, l) = h.until(slot, 25_000) { it.id == SHORT && it.state == PLAYING }
    check(loaded, "load() switches video and plays it ($l)")
    check(onMain { state.videoId } == SHORT, "the state names the new video")
    check(onMain { state.error } == null, "no error along the way (${onMain { state.error }})")
}

/** What the app asked for last, the oracle the page must converge to. */
private class Intent {
    var id: String? = null
    var playing = false
    var position: Double? = null
    var volume = 100
    var muted = false
    var rate = 1.0

    /** The commands sent, in order, for the failure report. */
    val trail = ArrayDeque<String>()

    fun note(command: String) {
        trail.addLast(command)
        if (trail.size > 12) trail.removeFirst()
    }

    override fun toString() = "id=$id playing=$playing position=$position volume=$volume muted=$muted rate=$rate"
}

private val rates = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

/** One random command on [state], recorded in [intent]. Runs on the main thread. */
private fun randomCommand(
    state: YouTubePlayerState,
    intent: Intent,
    random: Random,
    loads: Boolean,
) {
    when (random.nextInt(if (loads) 8 else 7)) {
        0, 1 -> {
            state.play()
            intent.playing = true
            intent.note("play")
        }
        2 -> {
            state.pause()
            intent.playing = false
            intent.note("pause")
        }
        3 -> {
            val to = random.nextInt(5, 200).toDouble()
            state.seekTo(to)
            intent.position = to
            intent.note("seek $to")
        }
        4 -> {
            val v = random.nextInt(0, 101)
            state.volume = v / 100f
            intent.volume = v
            intent.note("volume $v")
        }
        5 -> {
            intent.muted = !intent.muted
            state.isMuted = intent.muted
            intent.note("muted ${intent.muted}")
        }
        6 -> {
            val r = rates.random(random)
            state.playbackSpeed = r
            intent.rate = r.toDouble()
            intent.note("rate $r")
        }
        else -> {
            val id = listOf(LONG, SAMPLE).random(random)
            val start = random.nextInt(0, 60).toDouble()
            val autoplay = random.nextBoolean()
            state.load(id, start, autoplay)
            intent.note("load $id $start autoplay=$autoplay")
            intent.id = id
            intent.position = start
            intent.playing = autoplay
        }
    }
}

/** The page matches [intent], position aside. */
private fun matches(
    snap: Snap,
    intent: Intent,
): Boolean =
    snap.id == intent.id &&
        snap.volume == intent.volume &&
        snap.muted == intent.muted &&
        abs(snap.rate - intent.rate) < 0.01 &&
        (if (intent.playing) snap.state == PLAYING else snap.state in listOf(PAUSED, CUED, ENDED))

private fun beforeReady(
    h: Harness,
    random: Random,
) {
    repeat(3) { round ->
        val state = YouTubePlayerState()
        val intent = Intent()
        onMain {
            repeat(random.nextInt(4, 14)) { randomCommand(state, intent, random, loads = true) }
            if (intent.id == null) {
                state.load(LONG, 30.0, autoplay = true)
                intent.id = LONG
                intent.position = 30.0
                intent.playing = true
            }
        }
        log("round $round intent before the surface: $intent")
        val slot = h.add(Slot(state, 20, 20, 640, 360))
        check(h.ready(slot), "round $round: the player comes up")
        val (converged, snap) = h.until(slot, 30_000) { matches(it, intent) }
        check(converged, "round $round: the player took every call made before it was up ($intent / $snap)")
        if (!intent.playing) {
            onMain { state.play() }
            check(h.playing(slot).first, "round $round: and plays when asked")
        }
        val position = intent.position
        if (position != null) {
            val t = h.snapshot(slot)?.time ?: -1.0
            check(t >= position - 1.5, "round $round: from the position asked ($position, at $t)")
        }
        h.remove(slot)
        Thread.sleep(500)
    }
}

private fun storm(
    h: Harness,
    random: Random,
    iterations: Int,
) {
    val state = YouTubePlayerState(LONG, autoplay = true)
    val slot = h.add(Slot(state, 20, 20, 640, 360))
    check(h.ready(slot), "the player comes up")
    check(h.playing(slot).first, "and autoplays")
    val intent =
        Intent().apply {
            id = LONG
            playing = true
        }
    val count = iterations * 15
    repeat(count) {
        onMain { randomCommand(state, intent, random, loads = random.nextInt(20) == 0) }
        Thread.sleep(random.nextLong(0, 60))
    }
    log("after $count commands: $intent; last: ${intent.trail.joinToString(", ")}")
    val (converged, snap) = h.until(slot, 30_000) { matches(it, intent) }
    check(converged, "the player settles on the last of $count commands ($intent / $snap)")
    Thread.sleep(3000)
    val later = h.snapshot(slot)
    check(later != null && matches(later, intent), "and stays there ($later)")
    val position = intent.position
    if (position != null && converged) {
        check((snap?.time ?: -1.0) >= position - 1.5, "at or after the last position asked ($position, ${snap?.time})")
    }
    check(
        waitFor(5000) {
            val page = h.snapshot(slot) ?: return@waitFor false
            onMain {
                state.videoId == page.id &&
                    state.isPlaying == (page.state == PLAYING) &&
                    abs(state.playbackSpeed - page.rate) < 0.01 &&
                    abs(state.currentTime - page.time) < 1.5
            }
        },
        "the state mirrors the player (${onMain {
            "${state.videoId} ${state.playbackState} ${state.currentTime} ${state.playbackSpeed}"
        }} / ${h.snapshot(
            slot,
        )})",
    )
    check(onMain { state.error } == null, "no error (${onMain { state.error }})")
}

private fun remount(
    h: Harness,
    random: Random,
    iterations: Int,
) {
    val state = YouTubePlayerState(LONG, startSeconds = 20.0, autoplay = true)
    val slot = h.add(Slot(state, 20, 20, 640, 360))
    check(h.ready(slot), "the player comes up")
    check(h.playing(slot).first, "and plays")
    repeat(maxOf(3, iterations / 2)) { round ->
        val paused = round % 3 == 2
        if (paused) {
            onMain { state.pause() }
            h.until(slot, 10_000) { it.state == PAUSED }
        }
        val before = h.snapshot(slot)?.time ?: 0.0
        onMain { slot.shown = false }
        check(waitFor(3000) { !onMain { state.isReady } }, "round $round: a surface gone leaves the state not ready")
        Thread.sleep(random.nextLong(0, 1500))
        onMain { slot.shown = true }
        check(h.ready(slot), "round $round: the player comes back")
        if (paused) {
            Thread.sleep(1500)
            check(h.snapshot(slot)?.state != PLAYING, "round $round: a paused video stays paused")
            onMain { state.play() }
        }
        val (resumed, snap) = h.until(slot, 30_000) { it.id == LONG && it.state == PLAYING && it.time >= before - 1.0 }
        check(resumed, "round $round: the video resumes at ${"%.1f".format(before)} (${snap?.state} at ${snap?.time})")
    }
}

private fun options(h: Harness) {
    val state = YouTubePlayerState(LONG, startSeconds = 60.0, autoplay = true)
    val slot = h.add(Slot(state, 20, 20, 640, 360))
    check(h.ready(slot), "the player comes up")
    check(h.playing(slot).first, "and plays")
    val variants =
        listOf(
            YouTubePlayerOptions(privacyEnhanced = false),
            YouTubePlayerOptions(interfaceLanguage = "fr"),
            YouTubePlayerOptions(captionsLanguage = "en"),
            YouTubePlayerOptions(),
        )
    for (options in variants) {
        val before = h.snapshot(slot)?.time ?: 0.0
        onMain { slot.options = options }
        Thread.sleep(500)
        check(h.ready(slot), "$options: the player comes back")
        val (resumed, snap) = h.until(slot, 30_000) { it.state == PLAYING && it.time >= before - 1.0 }
        check(resumed, "$options: the video resumes at ${"%.1f".format(before)} (${snap?.state} at ${snap?.time})")
    }
}

private fun errors(h: Harness) {
    val state = YouTubePlayerState()
    val slot = h.add(Slot(state, 20, 20, 640, 360))
    check(h.ready(slot), "the player comes up with no video")
    for (bad in listOf("bad id!", "short", "aaaaaaaaaaa")) {
        onMain { state.load(bad) }
        check(waitFor(20_000) { onMain { state.error } != null }, "'$bad' is reported (${onMain { state.error }})")
        check(!onMain { state.isLoading }, "'$bad': an error is not loading")
        onMain { state.load(SAMPLE) }
        check(onMain { state.error } == null, "'$bad': the next load clears the error")
        check(
            h.until(slot, 25_000) { it.id == SAMPLE && it.state == PLAYING }.first,
            "'$bad': and the good video plays",
        )
    }
}

private fun ended(h: Harness) {
    val ends = AtomicInteger()
    val state = YouTubePlayerState(SHORT).apply { onPlaybackEnded = { ends.incrementAndGet() } }
    val slot = h.add(Slot(state, 20, 20, 640, 360))
    check(h.ready(slot), "the player comes up")
    onMain { state.play() }
    val (_, playing) = h.playing(slot)
    val duration = playing?.duration ?: 19.0
    onMain { state.seekTo(duration - 3) }
    val (stopped, end) = h.until(slot, 15_000) { it.state == ENDED }
    check(stopped, "the video reaches its end ($end)")
    check(waitFor(3000) { onMain { state.playbackState } == YouTubePlaybackState.ENDED }, "the state says ENDED")
    check(waitFor(3000) { ends.get() == 1 }, "onPlaybackEnded ran once (${ends.get()})")
    check(!onMain { state.isPlaying }, "and nothing plays")

    onMain {
        state.loop = true
        state.play()
    }
    check(h.playing(slot).first, "play() after the end starts over")
    onMain { state.seekTo(duration - 2) }
    val (looped, wrapped) = h.until(slot, 15_000) { it.state == PLAYING && it.time < 5 }
    check(looped, "with loop on, the end starts the video over ($wrapped)")
    check(ends.get() == 1, "without calling onPlaybackEnded (${ends.get()})")
}

private fun multi(h: Harness) {
    val slots =
        listOf(LONG, SAMPLE, SHORT).mapIndexed { i, id ->
            h.add(Slot(YouTubePlayerState(id), 20 + (i % 2) * 520, 20 + (i / 2) * 300, 480, 270))
        }
    slots.forEachIndexed { i, slot -> check(h.ready(slot), "player $i comes up") }
    slots.forEachIndexed { i, slot ->
        val (cued, c) = h.until(slot, 15_000) { it.state == CUED && it.id != null }
        check(cued, "player $i cues its video ($c)")
    }
    onMain {
        slots[1].state.isMuted = true
        slots[2].state.volume = 0.2f
    }
    val muted = h.until(slots[1], 5000) { it.muted }.first
    val quiet = h.until(slots[2], 5000) { it.volume == 20 }.first
    val s = slots.map { h.snapshot(it) }
    check(muted && s[0]?.muted == false && s[2]?.muted == false, "only player 1 is muted ($s)")
    check(quiet && s[0]?.volume == 100, "only player 2 is at 20 ($s)")
    check(s.map { it?.id } == listOf(LONG, SAMPLE, SHORT), "each holds its own video (${s.map { it?.id }})")

    onMain { slots[0].state.play() }
    check(h.playing(slots[0]).first, "player 0 plays")
    // YouTube lets one of its players start from a script while another plays, or not (one
    // automatic playback at a time): whatever it does, each state must say what its player does.
    onMain { slots[2].state.play() }
    Thread.sleep(8000)
    val both = listOf(h.snapshot(slots[0]), h.snapshot(slots[2]))
    log("player 2 asked to play while player 0 plays: ${both.map { it?.state }}")
    for ((i, slot) in listOf(0 to slots[0], 2 to slots[2])) {
        check(
            waitFor(3000) { onMain { slot.state.isPlaying } == (h.snapshot(slot)?.state == PLAYING) },
            "player $i: the state says what its player does (${onMain { slot.state.playbackState }} / ${h.snapshot(
                slot,
            )?.state})",
        )
    }
    check(h.snapshot(slots[1])?.state != PLAYING, "player 1 was asked nothing and does not play")

    onMain { slots[0].state.pause() }
    check(h.until(slots[0], 10_000) { it.state == PAUSED }.first, "pausing player 0")
    onMain { slots[2].state.play() }
    check(h.playing(slots[2]).first, "then player 2 plays")
    Thread.sleep(1000)
    check(h.snapshot(slots[0])?.state == PAUSED, "and player 0 stays paused")

    // play() the moment the player is up, while it is still cueing its video: YouTube drops a
    // playVideo() made then, the state must ask again once the video is cued.
    onMain { slots[2].state.pause() }
    slots.forEach { h.remove(it) }
    val eager = h.add(Slot(YouTubePlayerState(SAMPLE), 20, 20))
    val asked =
        waitFor(45_000) {
            onMain { eager.state.isReady.also { up -> if (up) eager.state.play() } }
        }
    check(asked, "the eager player comes up")
    val (eagerPlays, e) = h.playing(eager)
    check(eagerPlays, "play() right after ready plays once the video is cued ($e)")
    if (!eagerPlays) {
        log("eager state says ${onMain { eager.state.playbackState }}; asking play() again")
        onMain { eager.state.play() }
        log("a second play(): ${h.playing(eager).second}")
    }
}

private fun lifecycle(
    h: Harness,
    random: Random,
    iterations: Int,
) {
    fun resources(): String =
        if (Platform.Current == Platform.Windows) {
            "handles=${Win32.handleCount()} gdi=${Win32.guiObjects(
                0,
            )} user=${Win32.guiObjects(1)} engine=${Win32.webViewProcesses()} threads=${Thread.activeCount()}"
        } else {
            "threads=${Thread.activeCount()}"
        }
    // Warm-up: the engine's shared processes start with the first WebView and stay.
    val warm = h.add(Slot(YouTubePlayerState(SAMPLE), 20, 20))
    check(h.ready(warm), "warm-up player comes up")
    h.remove(warm)
    Thread.sleep(3000)
    val handles = if (Platform.Current == Platform.Windows) Win32.handleCount() else 0
    val engine = if (Platform.Current == Platform.Windows) Win32.webViewProcesses() else 0
    val threads = Thread.activeCount()
    log("baseline ${resources()}")
    repeat(iterations) { round ->
        val live =
            List(random.nextInt(1, 4)) { i ->
                h.add(
                    Slot(
                        YouTubePlayerState(listOf(LONG, SAMPLE, SHORT).random(random), autoplay = random.nextBoolean()),
                        20 + i * 340,
                        20,
                        320,
                        200,
                    ),
                )
            }
        // Some go before they are up, some once they play.
        live.forEach { slot ->
            if (random.nextInt(3) == 0) {
                Thread.sleep(random.nextLong(0, 400))
            } else {
                h.ready(slot, 30_000)
            }
        }
        live.shuffled(random).forEach {
            h.remove(it)
            Thread.sleep(random.nextLong(0, 200))
        }
        if (round % 4 == 3) log("round ${round + 1}: ${resources()}")
    }
    Thread.sleep(5000)
    log("after ${resources()}")
    if (Platform.Current == Platform.Windows) {
        check(
            waitFor(15_000) {
                Win32.webViewProcesses() <= engine + 1
            },
            "WebView2 processes come back to ${engine + 1} (${Win32.webViewProcesses()})",
        )
        check(Win32.handleCount() - handles < 400, "handles do not pile up (${Win32.handleCount()} vs $handles)")
    }
    check(Thread.activeCount() - threads < 20, "threads do not pile up (${Thread.activeCount()} vs $threads)")
    val last = h.add(Slot(YouTubePlayerState(SAMPLE, autoplay = true), 20, 20))
    check(h.ready(last), "a player after the churn comes up")
    check(h.playing(last).first, "and plays")
}

private fun input(h: Harness) {
    val state = YouTubePlayerState(LONG, startSeconds = 30.0, autoplay = true)
    val slot = h.add(Slot(state, 20, 20, 640, 360, overlay = true))
    check(h.ready(slot), "the player comes up")
    check(h.playing(slot).first, "and plays")
    Thread.sleep(1500)
    val hwnd = h.window.get()
    // The overlay's centre from the slot's own bounds (bottom middle, 90 dp up, 64 dp square):
    // positionInWindow inside the NativeView's content slot is not relied upon.
    val density = slot.px[2] / slot.w.toFloat()
    val ox = slot.px[0] + slot.px[2] / 2
    val oy = slot.px[1] + slot.px[3] - ((90 + 32) * density).toInt()
    log(
        "overlay centre: computed ($ox, $oy), positionInWindow (${slot.overlayCenter.toList()}), slot ${slot.px.toList()}",
    )
    Win32.click(hwnd, ox, oy)
    check(
        waitFor(3000) {
            slot.overlayClicks.get() == 1
        },
        "the Compose overlay gets its click (${slot.overlayClicks.get()})",
    )
    Thread.sleep(1000)
    check(h.snapshot(slot)?.state == PLAYING, "and the player under it does not")
    val (x, y, w, hh) = slot.px.let { listOf(it[0], it[1], it[2], it[3]) }
    Win32.click(hwnd, x + w / 4, y + hh / 2)
    val (paused, p) = h.until(slot, 5000) { it.state == PAUSED }
    check(paused, "a click on the video reaches the YouTube player, which pauses (${p?.state})")
    check(waitFor(3000) { onMain { state.playbackState } == YouTubePlaybackState.PAUSED }, "and the state follows")
    Win32.click(hwnd, x + w / 4, y + hh / 2)
    check(h.playing(slot, 5000).first, "a second click plays again")
    check(slot.overlayClicks.get() == 1, "the overlay saw none of them (${slot.overlayClicks.get()})")

    // The same through the system input queue: a real click on the overlay lands on the
    // NativeView blending overlay window, one on the video on the Tao window.
    Win32.realClick(hwnd, ox, oy)
    check(
        waitFor(3000) { slot.overlayClicks.get() == 2 },
        "a real click reaches the overlay (${slot.overlayClicks.get()})",
    )
    Thread.sleep(1000)
    check(h.snapshot(slot)?.state == PLAYING, "and not the player under it (${h.snapshot(slot)?.state})")
    Win32.realClick(hwnd, x + w / 4, y + hh / 2)
    val (realPaused, rp) = h.until(slot, 5000) { it.state == PAUSED }
    check(realPaused, "a real click on the video pauses it (${rp?.state})")
    check(slot.overlayClicks.get() == 2, "without the overlay seeing it (${slot.overlayClicks.get()})")
}
