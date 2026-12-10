@file:OptIn(InternalMediaPlayerApi::class)

package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi
import dev.nucleusframework.mediaplayer.MediaPlaybackState
import dev.nucleusframework.mediaplayer.PlayerTrace
import dev.nucleusframework.mediaplayer.VideoPlayerState
import dev.nucleusframework.mediaplayer.audio.AudioPlayer
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.floor
import kotlin.random.Random
import kotlin.time.TimeSource

/**
 * The conformance suite: the contract (`docs/internals/media-player.md`, "Contract") checked
 * against a real engine, with real media and the frames it displays. The same scenarios, with the
 * same expected values, run on every platform through its [ConformanceHost]: a platform conforms
 * when all of them pass there, so what they check is identical everywhere.
 *
 * What is checked exactly: the sequence of states and events ([Conformance.expectTrace]), the
 * position after a seek, a pause, a stop and the end (to the millisecond), and the frame shown in
 * pause (to the frame, read from the number every fixture frame carries). What depends on the
 * hardware (how long a seek or a play takes, the position's drift while playing) is measured
 * against a budget ([Conformance.metric]) and reported.
 */
object PlayerConformance {
    class Scenario(
        val name: String,
        val run: suspend Conformance.() -> Unit,
    )

    private val core: List<Scenario> =
        listOf(
            Scenario("open-plays") { openPlays() },
            Scenario("open-paused-shows-first-frame") { openPaused() },
            Scenario("seek-paused-frame-exact") { seekPaused() },
            Scenario("seek-storm-frame-exact") { seekStorm() },
            Scenario("seek-playing") { seekPlaying() },
            Scenario("pause-freezes-position") { pauseFreezes() },
            Scenario("play-pause-latency") { playPauseLatency() },
            Scenario("end-stops-once") { endStopsOnce() },
            Scenario("loop-restarts") { loopRestarts() },
            Scenario("rate") { rate() },
            Scenario("clock-drift") { clockDrift() },
            Scenario("audio-only") { audioOnly() },
            Scenario("portrait") { portrait() },
            Scenario("metadata") { metadata() },
            Scenario(
                "missing-file",
            ) { expectError(host.fixtureUri("does-not-exist.mp4"), "missing file", ERROR_LOCAL_BUDGET_MS) },
            Scenario(
                "corrupt-file",
            ) { expectError(host.fixtureUri("corrupt.mp4"), "corrupt file", ERROR_LOCAL_BUDGET_MS) },
            Scenario("http-404") {
                host.notFoundUri?.let { expectError(it, "HTTP 404", ERROR_HTTP_BUDGET_MS) }
                    ?: skip("no HTTP server")
            },
            Scenario("connection-refused") { connectionRefused() },
            Scenario("reopen-replaces") { reopenReplaces() },
            Scenario("stop-rewinds") { stopRewinds() },
            Scenario("restart-after-end") { restartAfterEnd() },
            Scenario("dispose-while-loading") { disposeWhileLoading() },
            Scenario("dispose-while-playing") { disposeWhilePlaying() },
            Scenario("long-seek-frame-exact") { longSeek() },
            // Regressions of ComposeMediaPlayer's issue tracker, on every platform.
            Scenario("recover-after-error") { recoverAfterError() }, // #253
            Scenario("position-cadence") { positionCadence() }, // #228
            Scenario("remount-keeps-playing") { remountKeepsPlaying() }, // #137, #203
            Scenario("rotated-video") { rotatedVideo() }, // #202
        )

    val scenarios: List<Scenario> =
        core + audioScenarios + audioEffectScenarios + loudnessScenarios + timedMetadataScenarios + thumbnailScenarios +
            offlineScenarios +
            seekModeScenarios +
            statsScenarios +
            hlsScenarios +
            dashScenarios +
            smoothScenarios +
            playlistScenarios +
            trackScenarios +
            headerScenarios +
            sessionScenarios +
            multiPlayerScenarios +
            mediaApiScenarios +
            containerScenarios(core + audioScenarios)
}

/** One scenario's run: its checks, traces, metrics and players (released at the end). */
class Conformance(
    host: ConformanceHost,
) {
    /** The runner's host, or a [RemappedHost] while [inContainer] runs. */
    var host: ConformanceHost = host
        private set

    /** Runs [block] with the fixtures [remap] names (`colors-6s.mp4` → `colors-6s.mkv`) in their place. */
    suspend fun inContainer(
        remap: Map<String, String>,
        block: suspend Conformance.() -> Unit,
    ) {
        val runner = host
        host = RemappedHost(runner, remap)
        try {
            block()
        } finally {
            host = runner
        }
    }

    val notes = mutableListOf<String>()
    val metrics = mutableListOf<String>()
    private val players = mutableListOf<VideoPlayerState>()
    private val audioPlayers = mutableListOf<AudioPlayer>()

    // Copy-on-write: the trace grows on the player's serialized context and is read here.
    private class Trace {
        @kotlin.concurrent.Volatile var tokens: List<String> = emptyList()

        // The last state token: a state repeated after an event (buffering during a loop) is no change.
        var state: String? = null
    }

    // Keyed by the VideoPlayerState or AudioPlayer the trace belongs to.
    private val traces = mutableMapOf<Any, Trace>()

    fun check(
        condition: Boolean,
        what: () -> String,
    ) {
        if (!condition) throw AssertionError(what())
    }

    fun skip(why: String) {
        notes += "SKIP $why"
    }

    /** Records a measured duration; fails when it exceeds [budgetMs]. */
    fun metric(
        name: String,
        ms: Long,
        budgetMs: Long,
    ) {
        metrics += "$name=${ms}ms (budget ${budgetMs}ms)"
        check(ms <= budgetMs) { "$name took ${ms}ms, over its ${budgetMs}ms budget" }
    }

    suspend fun player(): VideoPlayerState {
        val p = host.createPlayer()
        players += p
        record(p, p.playback)
        return p
    }

    /** An [AudioPlayer] (no surface), released at the end of the scenario. */
    fun audioPlayer(): AudioPlayer {
        val p = AudioPlayer()
        audioPlayers += p
        record(p, p.playback)
        return p
    }

    private fun record(
        owner: Any,
        playback: MediaPlaybackState,
    ) {
        val trace = Trace()
        traces[owner] = trace
        playback.traceObserver = { entry ->
            val token =
                when (entry) {
                    is PlayerTrace.State ->
                        when {
                            entry.error != null -> "error:${entry.error!!::class.simpleName}"
                            entry.hasMedia && entry.isPlaying -> "playing"
                            entry.hasMedia -> "paused" // buffering is not part of the trace: it depends on I/O
                            entry.isLoading -> "loading"
                            else -> "idle"
                        }
                    PlayerTrace.Ended -> "ended"
                    PlayerTrace.Restarted -> "restart"
                    is PlayerTrace.ItemChanged -> "item:${entry.index}"
                }
            if (entry is PlayerTrace.State) {
                if (token != trace.state) {
                    trace.state = token
                    trace.tokens += token
                }
            } else {
                trace.tokens += token
            }
        }
    }

    /** The sequence of settled states and events of [p] so far, consecutive repeats collapsed. */
    fun trace(p: Any): List<String> = traces[p]?.tokens ?: emptyList()

    /**
     * The trace must be exactly [expected]: same states, same events, same order, nothing more.
     * A state is visible a moment before its trace entry (the entry closes the step that set it),
     * so a short wait for the trace to settle comes first.
     */
    suspend fun expectTrace(
        p: Any,
        vararg expected: String,
    ) {
        if (p !in traces) return skip("trace (no playback recorded)")
        val want = expected.toList()
        val start = TimeSource.Monotonic.markNow()
        while (trace(p) != want && start.elapsedNow().inWholeMilliseconds < TRACE_SETTLE_MS) delay(POLL_MS)
        val actual = trace(p)
        check(actual == want) { "trace ${actual.joinToString(" > ")}, expected ${want.joinToString(" > ")}" }
    }

    suspend fun releaseAll() {
        players.forEach { runCatching { host.release(it) } }
        players.clear()
        audioPlayers.forEach { runCatching { it.release() } }
        audioPlayers.clear()
    }

    /** Waits for [condition]; returns how long it took. */
    suspend fun awaitTrue(
        timeoutMs: Long,
        what: String,
        condition: suspend () -> Boolean,
    ): Long {
        val start = TimeSource.Monotonic.markNow()
        while (!condition()) {
            val elapsed = start.elapsedNow().inWholeMilliseconds
            if (elapsed > timeoutMs) throw AssertionError("timed out after ${timeoutMs}ms: $what")
            delay(POLL_MS)
        }
        return start.elapsedNow().inWholeMilliseconds
    }

    suspend fun opened(
        fixture: String,
        initial: InitialPlayerState = InitialPlayerState.PLAY,
    ): VideoPlayerState {
        val p = player()
        p.openUri(host.fixtureUri(fixture), initial)
        val ms = awaitTrue(OPEN_TIMEOUT_MS, "$fixture opens (error=${p.error})") { p.hasMedia || p.error != null }
        check(p.error == null) { "$fixture failed to open: ${p.error}" }
        metric("open", ms, OPEN_BUDGET_MS)
        return p
    }

    /** The frame number on screen, or null (unreadable now, or no read-back: see [hasReadBack]). */
    suspend fun frame(p: VideoPlayerState): Int? = host.displayedVideo(p)?.frameIndex()

    val hasReadBack: Boolean get() = host.readBack != null

    /** Waits until frame [expected] is on screen; returns how long it took. */
    suspend fun expectFrame(
        p: VideoPlayerState,
        expected: Int,
        what: String,
    ): Long {
        var last: Int? = null
        return try {
            awaitTrue(FRAME_TIMEOUT_MS, what) {
                last = frame(p)
                !hasReadBack || last == expected
            }.also { if (!hasReadBack) skip("frame of $what (no read-back)") }
        } catch (e: AssertionError) {
            throw AssertionError("$what: frame $last on screen, expected frame $expected")
        }
    }

    suspend fun expectStill(
        p: VideoPlayerState,
        what: String,
    ) {
        val t1 = p.currentTime
        delay(STILL_MS)
        val t2 = p.currentTime
        check(t1 == t2) { "$what: position moved from ${ms(t1)} to ${ms(t2)} while paused" }
    }

    suspend fun expectAdvancing(
        p: VideoPlayerState,
        what: String,
    ): Long {
        val t1 = p.currentTime
        return awaitTrue(ADVANCE_TIMEOUT_MS, "$what: position advances from ${ms(t1)}") { p.currentTime > t1 }
    }
}

/** Frame of a fixture shown at [seconds]. */
fun frameAt(seconds: Double): Int = floor(seconds * FIXTURE_FPS + 1e-6).toInt()

internal fun ms(seconds: Double): String = "${(seconds * 1000).toLong()}ms"

internal fun exactly(
    a: Double,
    b: Double,
): Boolean = abs(a - b) <= MS_TOLERANCE_S

internal fun sliderFor(
    p: VideoPlayerState,
    seconds: Double,
): Float = (seconds / p.duration * 1000).toFloat()

// ---- Scenarios ----

private suspend fun Conformance.openPlays() {
    val p = player()
    val start = TimeSource.Monotonic.markNow()
    p.openUri(host.fixtureUri("colors-6s.mp4"))
    check(p.isLoading && !p.hasMedia && !p.isPlaying) { "openUri: loading at once" }
    metric(
        "open",
        awaitTrue(OPEN_TIMEOUT_MS, "opens (error=${p.error})") { p.hasMedia || p.error != null },
        OPEN_BUDGET_MS,
    )
    check(p.isPlaying) { "plays after an open with PLAY" }
    val firstFrame = awaitTrue(FRAME_TIMEOUT_MS, "a frame is shown") { frame(p) != null || !hasReadBack }
    if (hasReadBack) metric("first-frame-after-ready", firstFrame, FIRST_FRAME_BUDGET_MS)
    metric("play-start", expectAdvancing(p, "playback"), PLAY_BUDGET_MS)
    check(p.metadata.width == 320 && p.metadata.height == 240) { "size ${p.metadata.width}x${p.metadata.height}" }
    check(p.aspectRatio == 320f / 240f) { "aspect ratio ${p.aspectRatio}" }
    metrics += "duration=${(p.duration * 1000).toLong()}ms"
    check(p.duration in 6.0..DURATION_MAX_S) { "duration ${p.duration}" }
    metrics += "open-to-playing=${start.elapsedNow().inWholeMilliseconds}ms"
    expectTrace(p, "loading", "playing")
}

private suspend fun Conformance.openPaused() {
    val p = opened("colors-6s.mp4", InitialPlayerState.PAUSE)
    check(!p.isPlaying) { "does not play after an open with PAUSE" }
    check(p.currentTime == 0.0) { "starts at exactly 0, not ${ms(p.currentTime)}" }
    expectFrame(p, 0, "first frame")
    expectStill(p, "paused open")
    check(p.currentTime == 0.0) { "still exactly 0, not ${ms(p.currentTime)}" }
    expectTrace(p, "loading", "paused")
}

private suspend fun Conformance.seekPaused() {
    val p = opened("colors-6s.mp4", InitialPlayerState.PAUSE)
    for (target in listOf(2.5, 4.533, 0.5, 5.9, 1.0, 3.0333)) {
        p.seekTo(sliderFor(p, target))
        check(exactly(p.currentTime, target)) { "seekTo($target) reports ${ms(p.currentTime)} at once" }
        val ms = expectFrame(p, frameAt(target), "frame of ${ms(target)}")
        if (hasReadBack) metric("seek-paused-to-frame", ms, SEEK_BUDGET_MS)
        check(exactly(p.currentTime, target)) { "after the seek to ${ms(target)} the position is ${ms(p.currentTime)}" }
        expectStill(p, "paused after the seek to ${ms(target)}")
        check(!p.isPlaying) { "a seek does not start playback" }
    }
    expectTrace(p, "loading", "paused")
}

private suspend fun Conformance.seekStorm() {
    val p = opened("long-60s.mp4", InitialPlayerState.PAUSE)
    val random = Random(7)
    val latencies = mutableListOf<Long>()
    repeat(SEEK_STORM) {
        repeat(5) { p.seekTo(random.nextFloat() * 1000f) } // only the last may land
        val target = (random.nextInt(0, 59_000) / 1000.0)
        p.seekTo(sliderFor(p, target))
        val reported = p.currentTime
        check(exactly(reported, target)) { "seekTo reports ${ms(reported)} at once, expected ${ms(target)}" }
        val ms = expectFrame(p, frameAt(target), "frame of ${ms(target)}")
        latencies += ms
        check(exactly(p.currentTime, target)) { "the last seek wins: ${ms(p.currentTime)}, expected ${ms(target)}" }
    }
    if (hasReadBack) metric("seek-storm-p90", latencies.sorted()[latencies.size * 9 / 10], SEEK_BUDGET_MS)
    expectTrace(p, "loading", "paused")
}

private suspend fun Conformance.seekPlaying() {
    val p = opened("long-60s.mp4")
    expectAdvancing(p, "playback")
    p.seekTo(sliderFor(p, 42.0))
    check(exactly(p.currentTime, 42.0)) { "reports the target at once: ${ms(p.currentTime)}" }
    awaitTrue(SEEK_TIMEOUT_MS, "seek lands and playback goes on") { p.currentTime > 42.0 }
    check(p.isPlaying) { "a seek keeps playing" }
    check(p.currentTime < 43.0) { "continues from the target, at ${ms(p.currentTime)}" }
    expectTrace(p, "loading", "playing")
}

private suspend fun Conformance.pauseFreezes() {
    val p = opened("long-60s.mp4")
    awaitTrue(ADVANCE_TIMEOUT_MS, "plays past 1.5 s") { p.currentTime > 1.5 }
    p.pause()
    check(!p.isPlaying) { "pause() is reflected at once" }
    delay(PAUSE_SETTLE_MS)
    val frozen = p.currentTime
    repeat(5) {
        delay(200)
        check(p.currentTime == frozen) { "the paused position moved: ${ms(frozen)} then ${ms(p.currentTime)}" }
    }
    val shown = frame(p)
    if (hasReadBack && shown != null) {
        val expected = frameAt(frozen)
        metrics += "pause-frame-offset=${shown - expected} frames"
        check(abs(shown - expected) <= PAUSE_FRAME_TOLERANCE) {
            "paused at ${ms(frozen)} (frame $expected) but frame $shown is on screen"
        }
    }
    expectTrace(p, "loading", "playing", "paused")
}

private suspend fun Conformance.playPauseLatency() {
    val p = opened("long-60s.mp4", InitialPlayerState.PAUSE)
    val plays = mutableListOf<Long>()
    val pauses = mutableListOf<Long>()
    repeat(PLAY_PAUSE_CYCLES) {
        p.play()
        plays += expectAdvancing(p, "play")
        delay(300)
        val t = TimeSource.Monotonic.markNow()
        p.pause()
        // Stopped: two reads a tick apart agree.
        var last = p.currentTime
        awaitTrue(PAUSE_TIMEOUT_MS, "pause stops the position") {
            delay(110)
            val now = p.currentTime
            (now == last).also { last = now }
        }
        pauses += t.elapsedNow().inWholeMilliseconds - 110
    }
    metric("play-p90", plays.sorted()[plays.size * 9 / 10], PLAY_BUDGET_MS)
    metric("pause-p90", pauses.sorted()[pauses.size * 9 / 10], PAUSE_BUDGET_MS)
    val expected = listOf("loading", "paused") + List(PLAY_PAUSE_CYCLES) { listOf("playing", "paused") }.flatten()
    expectTrace(p, *expected.toTypedArray())
}

private suspend fun Conformance.endStopsOnce() {
    val p = opened("video-only-3s.mp4")
    var ended = 0
    var restarts = 0
    p.onPlaybackEnded = { ended++ }
    p.onRestart = { restarts++ }
    awaitTrue(END_TIMEOUT_MS, "reaches the end") { ended > 0 }
    delay(SETTLE_MS)
    check(ended == 1) { "onPlaybackEnded called $ended times" }
    check(restarts == 0) { "onRestart called without loop" }
    check(!p.isPlaying) { "not playing at the end" }
    check(p.sliderPos == 1000f) { "slider at the end is ${p.sliderPos}" }
    check(p.currentTime == p.duration) { "position at the end ${ms(p.currentTime)}, duration ${ms(p.duration)}" }
    expectFrame(p, 3 * FIXTURE_FPS - 1, "last frame stays on screen")
    expectStill(p, "ended")
    expectTrace(p, "loading", "playing", "paused", "ended")
}

private suspend fun Conformance.loopRestarts() {
    val p = opened("portrait-2s.mp4", InitialPlayerState.PAUSE)
    p.loop = true
    var ended = 0
    var restarts = 0
    p.onPlaybackEnded = { ended++ }
    p.onRestart = { restarts++ }
    p.play()
    // How long the picture stands still across the loop (ComposeMediaPlayer#126: loop not smooth):
    // the longest run of one frame on screen, which at 30 fps is about 33 ms plus the read-back's
    // own period. Without a read-back, the position's (published every 100 ms).
    var longestStill = 0L
    var last: Any? = null
    var since = TimeSource.Monotonic.markNow()
    while (restarts < 2) {
        val now: Any? = if (hasReadBack) frame(p) else p.currentTime
        if (now != null && now != last) {
            longestStill = maxOf(longestStill, since.elapsedNow().inWholeMilliseconds)
            last = now
            since = TimeSource.Monotonic.markNow()
        }
        check(since.elapsedNow().inWholeMilliseconds < END_TIMEOUT_MS) { "stuck at $now while looping" }
        delay(POLL_MS)
    }
    metric("loop-gap", longestStill, LOOP_GAP_BUDGET_MS)
    check(ended == 0) { "onPlaybackEnded called while looping" }
    check(p.isPlaying) { "still playing after a loop" }
    val trace = trace(p)
    check(trace.take(4) == listOf("loading", "paused", "playing", "restart") && trace.drop(4).all { it == "restart" }) {
        "trace ${trace.joinToString(" > ")}, expected loading > paused > playing > restart (> restart)*"
    }
}

private suspend fun Conformance.rate() {
    val p = opened("long-60s.mp4", InitialPlayerState.PAUSE)
    p.playbackSpeed = 2f
    p.play()
    expectAdvancing(p, "playback at 2x")
    delay(500)
    val (advanced, elapsed) = measureAdvance(p, RATE_WINDOW_MS)
    val ratio = advanced / elapsed
    metrics += "rate-2x=${(ratio * 1000).toLong() / 1000.0}"
    check(abs(ratio - 2.0) <= RATE_TOLERANCE) { "advanced ${ms(advanced)} in ${ms(elapsed)} at 2x (ratio $ratio)" }
}

private suspend fun Conformance.clockDrift() {
    val p = opened("long-60s.mp4")
    expectAdvancing(p, "playback")
    delay(500)
    val (advanced, elapsed) = measureAdvance(p, DRIFT_WINDOW_MS)
    val drift = ((advanced - elapsed) * 1000).toLong()
    metric("drift-over-${DRIFT_WINDOW_MS / 1000}s", abs(drift), DRIFT_BUDGET_MS)
}

/**
 * Position advance against wall time over about [windowMs], both measured right after the
 * published position changes, so the 100 ms publishing period does not count as drift.
 */
private suspend fun Conformance.measureAdvance(
    p: VideoPlayerState,
    windowMs: Long,
): Pair<Double, Double> {
    suspend fun edge(): Pair<Double, TimeSource.Monotonic.ValueTimeMark> {
        val before = p.currentTime
        awaitTrue(ADVANCE_TIMEOUT_MS, "position changes") { p.currentTime != before }
        return p.currentTime to TimeSource.Monotonic.markNow()
    }
    val (p1, t1) = edge()
    delay(windowMs)
    val (p2, t2) = edge()
    return (p2 - p1) to ((t2 - t1).inWholeMilliseconds / 1000.0)
}

private suspend fun Conformance.audioOnly() {
    val p = opened("audio-only-3s.m4a")
    check(p.metadata.width == null && p.metadata.height == null) {
        "no video size, got ${p.metadata.width}x${p.metadata.height}"
    }
    check(p.aspectRatio == 16f / 9f) { "default aspect ratio, got ${p.aspectRatio}" }
    check(p.duration in AUDIO_DURATION_MIN_S..AUDIO_DURATION_MAX_S) { "duration ${p.duration}" }
    var ended = 0
    p.onPlaybackEnded = { ended++ }
    awaitTrue(END_TIMEOUT_MS, "audio ends") { ended > 0 }
    check(p.currentTime == p.duration) { "position at the end ${ms(p.currentTime)}" }
    expectTrace(p, "loading", "playing", "paused", "ended")
}

private suspend fun Conformance.portrait() {
    val p = opened("portrait-2s.mp4", InitialPlayerState.PAUSE)
    check(p.metadata.width == 240 && p.metadata.height == 320) { "size ${p.metadata.width}x${p.metadata.height}" }
    check(p.aspectRatio == 0.75f) { "aspect ratio ${p.aspectRatio}" }
    expectFrame(p, 0, "first frame")
    host.displayedVideo(p)?.let { v ->
        check(v.segment() == 5) { "cyan shown (segment ${v.segment()}, #${v.pixel(0.5f, 0.375f).toString(16)})" }
    }
}

private suspend fun Conformance.metadata() {
    val p = opened("colors-6s.mp4", InitialPlayerState.PAUSE)
    val m = p.metadata
    // A field a platform cannot report stays null; a reported field must be exact.
    m.frameRate?.let { check(abs(it - 30f) < 0.01f) { "frame rate $it" } } ?: skip("frameRate not reported")
    m.audioChannels?.let { check(it == 2) { "channels $it" } } ?: skip("audioChannels not reported")
    m.audioSampleRate?.let { check(it == 48_000) { "sample rate $it" } } ?: skip("audioSampleRate not reported")
    m.duration?.let { check(it == (p.duration * 1000).toLong()) { "metadata duration $it vs ${ms(p.duration)}" } }
        ?: skip("duration")
}

private suspend fun Conformance.expectError(
    uri: String,
    what: String,
    budgetMs: Long,
) {
    val p = player()
    var ended = 0
    p.onPlaybackEnded = { ended++ }
    p.openUri(uri)
    check(p.isLoading) { "$what: loading while it opens" }
    metric(
        "error-$what".replace(' ', '-'),
        awaitTrue(ERROR_TIMEOUT_MS, "$what reports an error") {
            p.error != null
        },
        budgetMs,
    )
    check(!p.hasMedia && !p.isLoading && !p.isPlaying) {
        "$what: hasMedia=${p.hasMedia} isLoading=${p.isLoading} isPlaying=${p.isPlaying}"
    }
    p.play()
    p.seekTo(500f)
    delay(SETTLE_MS)
    check(!p.isPlaying && ended == 0) { "$what: commands after the error do nothing" }
    expectTrace(p, "loading", "error:SourceError")
}

private suspend fun Conformance.connectionRefused() {
    val uri = host.refusedUri ?: return skip("no refused endpoint")
    val p = player()
    p.openUri(uri)
    metric(
        "error-refused",
        awaitTrue(ERROR_TIMEOUT_MS, "a refused connection reports an error") {
            p.error != null
        },
        ERROR_REFUSED_BUDGET_MS,
    )
    expectTrace(p, "loading", "error:NetworkError")
}

private suspend fun Conformance.reopenReplaces() {
    val p = player()
    p.openUri(host.fixtureUri("colors-6s.mp4"))
    p.openUri(host.fixtureUri("portrait-2s.mp4"), InitialPlayerState.PAUSE)
    awaitTrue(OPEN_TIMEOUT_MS, "the second source opens") { p.hasMedia || p.error != null }
    delay(SETTLE_MS)
    check(p.metadata.width == 240 && p.metadata.height == 320) {
        "ends on the last source, got ${p.metadata.width}x${p.metadata.height}"
    }
    check(!p.isPlaying) { "the last source's PAUSE wins" }
    expectFrame(p, 0, "the second source's first frame")
    host.displayedVideo(p)?.let { check(it.segment() == 5) { "and it is the second source (segment ${it.segment()})" } }
    expectTrace(p, "loading", "paused")
}

private suspend fun Conformance.stopRewinds() {
    val p = opened("colors-6s.mp4")
    awaitTrue(ADVANCE_TIMEOUT_MS, "plays past 1.3s") { p.currentTime > 1.3 }
    p.stop()
    check(!p.isPlaying && p.sliderPos == 0f && p.currentTime == 0.0) {
        "stop(): paused at exactly 0 at once (${ms(p.currentTime)})"
    }
    expectFrame(p, 0, "first frame after stop")
    check(p.currentTime == 0.0) { "still exactly 0 after the engine stopped: ${ms(p.currentTime)}" }
    check(p.hasMedia) { "the media stays loaded" }
    expectStill(p, "stopped")
    expectTrace(p, "loading", "playing", "paused")
}

private suspend fun Conformance.restartAfterEnd() {
    val p = opened("portrait-2s.mp4")
    var ended = 0
    p.onPlaybackEnded = { ended++ }
    awaitTrue(END_TIMEOUT_MS, "reaches the end") { ended > 0 }
    p.play()
    check(p.isPlaying) { "play() after the end is reflected at once" }
    awaitTrue(SEEK_TIMEOUT_MS, "starts over") { p.currentTime < 1.0 }
    awaitTrue(END_TIMEOUT_MS, "ends again") { ended == 2 }
    expectTrace(p, "loading", "playing", "paused", "ended", "playing", "paused", "ended")
}

private suspend fun Conformance.disposeWhileLoading() {
    val p = player()
    var called = 0
    p.onPlaybackEnded = { called++ }
    p.openUri(host.fixtureUri("colors-6s.mp4"))
    host.release(p)
    delay(SETTLE_MS * 2)
    check(called == 0) { "no callback after dispose" }
    check(!p.isPlaying && !p.hasMedia) { "nothing after dispose" }
    expectTrace(p, "loading")
}

private suspend fun Conformance.disposeWhilePlaying() {
    val p = opened("portrait-2s.mp4")
    var called = 0
    p.onPlaybackEnded = { called++ }
    expectAdvancing(p, "playback")
    host.release(p)
    delay(3_000)
    check(called == 0) { "onPlaybackEnded after dispose" }
    p.play()
    p.seekTo(10f)
    check(!p.isPlaying) { "play() after dispose does nothing" }
    expectTrace(p, "loading", "playing")
}

private suspend fun Conformance.longSeek() {
    val p = opened("long-60s.mp4", InitialPlayerState.PAUSE)
    for (target in listOf(45.5, 59.9, 12.0333, 30.0)) {
        p.seekTo(sliderFor(p, target))
        expectFrame(p, frameAt(target), "frame of ${ms(target)}")
        check(exactly(p.currentTime, target)) { "position ${ms(p.currentTime)}, expected ${ms(target)}" }
    }
}

/** A failed source never poisons the player: the next open plays (ComposeMediaPlayer#253). */
private suspend fun Conformance.recoverAfterError() {
    val p = player()
    for (bad in listOf("corrupt.mp4", "does-not-exist.mp4")) {
        p.openUri(host.fixtureUri(bad))
        awaitTrue(ERROR_TIMEOUT_MS, "$bad fails") { p.error != null }
        p.openUri(host.fixtureUri("colors-6s.mp4"), InitialPlayerState.PAUSE)
        awaitTrue(OPEN_TIMEOUT_MS, "the next source opens after $bad (error=${p.error})") {
            p.hasMedia ||
                p.error != null
        }
        check(p.error == null) { "the source after $bad failed too: ${p.error}" }
        expectFrame(p, 0, "first frame after $bad")
        p.play()
        expectAdvancing(p, "playback after $bad")
    }
    expectTrace(
        p,
        "loading",
        "error:SourceError",
        "loading",
        "paused",
        "playing",
        "loading",
        "error:SourceError",
        "loading",
        "paused",
        "playing",
    )
}

/** The position is published every 100 ms on every platform (ComposeMediaPlayer#228: once a second on the web). */
private suspend fun Conformance.positionCadence() {
    val p = opened("long-60s.mp4")
    expectAdvancing(p, "playback")
    val seen = mutableSetOf<Double>()
    val start = TimeSource.Monotonic.markNow()
    while (start.elapsedNow().inWholeMilliseconds < CADENCE_WINDOW_MS) {
        seen += p.currentTime
        delay(POLL_MS)
    }
    metrics += "position-updates-per-s=${seen.size * 1000 / CADENCE_WINDOW_MS}"
    check(seen.size >= CADENCE_WINDOW_MS / 100 - 2) {
        "${seen.size} distinct positions in ${CADENCE_WINDOW_MS}ms, expected one every 100 ms"
    }
}

/**
 * A surface recomposed for the same state (screen left and come back, a list item recycled)
 * shows the video again and playback goes on (ComposeMediaPlayer#137, #203).
 */
private suspend fun Conformance.remountKeepsPlaying() {
    val p = opened("long-60s.mp4", InitialPlayerState.PAUSE)
    p.seekTo(sliderFor(p, 20.5))
    expectFrame(p, frameAt(20.5), "frame before the remount")
    if (!host.remount(p)) return skip("no composition to remount in")
    expectFrame(p, frameAt(20.5), "the same frame after the remount")
    p.play()
    expectAdvancing(p, "playback after the remount")
    check(host.remount(p)) { "second remount" }
    expectAdvancing(p, "playback after a remount while playing")
    p.pause()
    delay(PAUSE_SETTLE_MS)
    expectFrame(p, frameAt(p.currentTime), "the paused frame after remounts")
}

/** A track stored landscape with "rotate 90" is a portrait video (ComposeMediaPlayer#202). */
private suspend fun Conformance.rotatedVideo() {
    val p = opened("rotated-2s.mp4", InitialPlayerState.PAUSE)
    check(p.metadata.width == 240 && p.metadata.height == 320) {
        "displayed size ${p.metadata.width}x${p.metadata.height}, expected 240x320"
    }
    check(p.aspectRatio == 0.75f) { "aspect ratio ${p.aspectRatio}, expected 0.75" }
    if (!hasReadBack) return skip("rotated picture (no read-back)")
    // Rotated 90 degrees clockwise, the band painted at the bottom of the stored frame is on the left.
    var shown: DisplayedVideo? = null
    try {
        awaitTrue(FRAME_TIMEOUT_MS, "the picture is shown") {
            shown = host.displayedVideo(p)
            shown?.let { segmentOf(it.pixel(0.6f, 0.5f)) } == 1
        }
    } catch (
        @Suppress("SwallowedException") e: AssertionError,
    ) {
        // Reported below, with what is on screen.
    }
    val v = shown ?: throw AssertionError("nothing to read on screen")
    val centre = segmentOf(v.pixel(0.6f, 0.5f))
    check(centre == 1) {
        val row = listOf(0.1f, 0.3f, 0.5f, 0.7f, 0.9f).joinToString { "#" + v.pixel(it, 0.5f).toString(16) }
        "green shown at the centre (segment $centre; across the middle: $row)"
    }
    val left = v.pixel(0.1f, 0.5f)
    val right = v.pixel(0.9f, 0.5f)
    check(segmentOf(left) == -1 && segmentOf(right) == 1) {
        "the band is on the left of the rotated picture (left #${left.toString(16)}, right #${right.toString(16)})"
    }
}

// ---- Budgets and tolerances ----

internal const val POLL_MS = 10L
internal const val TRACE_SETTLE_MS = 1_000L
private const val MS_TOLERANCE_S = 0.0015 // slider float rounding: one millisecond either way
internal const val OPEN_TIMEOUT_MS = 15_000L
internal const val ERROR_TIMEOUT_MS = 30_000L
internal const val SEEK_TIMEOUT_MS = 5_000L
internal const val FRAME_TIMEOUT_MS = 4_000L
internal const val END_TIMEOUT_MS = 10_000L
internal const val ADVANCE_TIMEOUT_MS = 5_000L
internal const val PAUSE_TIMEOUT_MS = 3_000L
internal const val STILL_MS = 700L
internal const val SETTLE_MS = 500L
internal const val PAUSE_SETTLE_MS = 400L
internal const val RATE_WINDOW_MS = 4_000L
internal const val RATE_TOLERANCE = 0.06
internal const val DRIFT_WINDOW_MS = 5_000L
private const val DURATION_MAX_S = 6.05

// AVFoundation leaves out the AAC encoder's priming samples (2112, 44 ms at 48 kHz): 2.964 s
// where Media Foundation, ExoPlayer and the browsers count 3.008 s.
private const val AUDIO_DURATION_MIN_S = 2.95
private const val AUDIO_DURATION_MAX_S = 3.1
private const val SEEK_STORM = 15
private const val PLAY_PAUSE_CYCLES = 8
private const val PAUSE_FRAME_TOLERANCE = 0
private const val CADENCE_WINDOW_MS = 2_000L

// Budgets: what the slowest supported hardware (an entry-level 2021 phone) must meet. Measured
// values per platform are in the docs; a regression shows there before it breaks a budget.
internal const val OPEN_BUDGET_MS = 2_000L
internal const val FIRST_FRAME_BUDGET_MS = 1_000L
internal const val PLAY_BUDGET_MS = 1_000L
internal const val PAUSE_BUDGET_MS = 400L
internal const val SEEK_BUDGET_MS = 1_500L
internal const val DRIFT_BUDGET_MS = 80L
internal const val ERROR_LOCAL_BUDGET_MS = 2_000L
internal const val ERROR_HTTP_BUDGET_MS = 3_000L
internal const val ERROR_REFUSED_BUDGET_MS = 25_000L
internal const val LOOP_GAP_BUDGET_MS = 500L
