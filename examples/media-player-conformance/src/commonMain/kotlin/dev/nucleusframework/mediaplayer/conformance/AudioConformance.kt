package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.audio.AudioPlayer
import dev.nucleusframework.mediaplayer.audio.AudioPlayerState
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.time.TimeSource

/**
 * The audio player's scenarios ([AudioPlayer], `audio-player`), run with the video ones by every
 * platform's runner. They hold the audio player to the same contract as the video player, with
 * the same exact values, on each format every platform must decode: AAC (M4A), MP3, FLAC, WAV.
 */
internal val audioScenarios: List<PlayerConformance.Scenario> =
    listOf(
        PlayerConformance.Scenario("audio-format-aac") { audioFormat("audio-only-3s.m4a", AAC_DURATION_MS) },
        PlayerConformance.Scenario("audio-format-mp3") { audioFormat("tone-4s.mp3", TONE_DURATION_MS) },
        PlayerConformance.Scenario("audio-format-flac") { audioFormat("tone-4s.flac", TONE_DURATION_MS) },
        PlayerConformance.Scenario("audio-format-wav") { audioFormat("tone-4s.wav", TONE_DURATION_MS) },
        PlayerConformance.Scenario("audio-loop") { audioLoop() },
        PlayerConformance.Scenario("audio-stop-rewinds") { audioStopRewinds() },
        PlayerConformance.Scenario("audio-rate") { audioRate() },
        PlayerConformance.Scenario("audio-reopen") { audioReopen() },
        PlayerConformance.Scenario("audio-only-decoding") { audioOnlyDecoding() },
        PlayerConformance.Scenario("audio-missing-file") {
            audioError(host.fixtureUri("does-not-exist.mp3"), "missing file", "SourceError", ERROR_LOCAL_BUDGET_MS)
        },
        PlayerConformance.Scenario("audio-http-404") {
            host.notFoundUri?.let { audioError(it, "HTTP 404", "SourceError", ERROR_HTTP_BUDGET_MS) }
                ?: skip("no HTTP server")
        },
        PlayerConformance.Scenario("audio-connection-refused") {
            host.refusedUri?.let { audioError(it, "refused", "NetworkError", ERROR_REFUSED_BUDGET_MS) }
                ?: skip("no refused endpoint")
        },
    )

private suspend fun Conformance.openedAudio(
    fixture: String,
    loop: Boolean = false,
): AudioPlayer {
    val p = audioPlayer()
    p.play(host.fixtureUri(fixture), loop)
    check(p.state == AudioPlayerState.BUFFERING) { "play(url): buffering at once, not ${p.state}" }
    val ms =
        awaitTrue(OPEN_TIMEOUT_MS, "$fixture opens (error=${p.error})") {
            p.currentDuration() != null || p.error != null
        }
    check(p.error == null) { "$fixture failed to open: ${p.error}" }
    metric("open", ms, OPEN_BUDGET_MS)
    return p
}

private suspend fun Conformance.audioAdvancing(
    p: AudioPlayer,
    what: String,
): Long {
    val from = p.positionMs
    return awaitTrue(ADVANCE_TIMEOUT_MS, "$what: position advances from ${from}ms") { p.positionMs > from }
}

private suspend fun Conformance.audioStill(
    p: AudioPlayer,
    what: String,
) {
    val t1 = p.positionMs
    delay(STILL_MS)
    val t2 = p.positionMs
    check(t1 == t2) { "$what: position moved from ${t1}ms to ${t2}ms while paused" }
}

/** One format, end to end: open, play, pause, exact seek, resume, end. */
private suspend fun Conformance.audioFormat(
    fixture: String,
    nominalMs: Long,
) {
    var errors = 0
    var ended = 0
    val p = openedAudio(fixture)
    p.setOnErrorListener { errors++ }
    p.playback.onPlaybackEnded = { ended++ }
    val duration = p.durationMs
    metrics += "duration=${duration}ms (nominal ${nominalMs}ms)"
    check(duration in nominalMs - DURATION_SLACK_BEFORE_MS..nominalMs + DURATION_SLACK_AFTER_MS) {
        "duration ${duration}ms, nominal ${nominalMs}ms"
    }
    p.playback.metadata.audioSampleRate
        ?.let { check(it == FIXTURE_SAMPLE_RATE) { "sample rate $it" } }
        ?: skip("sample rate (not reported)")
    p.playback.metadata.audioChannels
        ?.let { check(it == FIXTURE_CHANNELS) { "channels $it" } }
        ?: skip("channels (not reported)")
    check(p.playback.metadata.width == null) { "no video size for audio, got ${p.playback.metadata.width}" }

    metric("first-advance", audioAdvancing(p, "playback"), PLAY_BUDGET_MS)
    p.pause()
    check(p.state == AudioPlayerState.PAUSED) { "pause() is reflected at once: ${p.state}" }
    delay(PAUSE_SETTLE_MS)
    audioStill(p, "paused")

    val t = TimeSource.Monotonic.markNow()
    p.seekTo(SEEK_TARGET_MS)
    check(p.positionMs == SEEK_TARGET_MS) { "seekTo reports the target at once: ${p.positionMs}ms" }
    delay(SETTLE_MS)
    check(
        p.positionMs == SEEK_TARGET_MS,
    ) { "a paused seek lands on ${SEEK_TARGET_MS}ms exactly, got ${p.positionMs}ms" }
    metrics += "seek-settled-within=${t.elapsedNow().inWholeMilliseconds}ms"
    audioStill(p, "paused after a seek")

    p.play()
    audioAdvancing(p, "resume after a seek")
    check(p.positionMs in SEEK_TARGET_MS..SEEK_TARGET_MS + RESUME_WINDOW_MS) {
        "resumes from the target, at ${p.positionMs}ms"
    }
    p.seekTo(duration - NEAR_END_MS)
    awaitTrue(END_TIMEOUT_MS, "reaches the end") { ended > 0 }
    delay(SETTLE_MS)
    check(ended == 1) { "onPlaybackEnded called $ended times" }
    check(p.state == AudioPlayerState.PAUSED) { "paused at the end: ${p.state}" }
    check(p.positionMs == duration) { "position at the end ${p.positionMs}ms, duration ${duration}ms" }
    check(errors == 0) { "error listener called $errors times" }
    expectTrace(p, "loading", "playing", "paused", "playing", "paused", "ended")
}

private suspend fun Conformance.audioLoop() {
    var ended = 0
    var restarts = 0
    val p = openedAudio("tone-4s.wav", loop = true)
    p.playback.onPlaybackEnded = { ended++ }
    p.playback.onRestart = { restarts++ }
    audioAdvancing(p, "playback")
    p.seekTo(p.durationMs - NEAR_END_MS)
    // The position must keep moving across the wrap: the longest time it stands still.
    var longestStill = 0L
    var last = p.positionMs
    var since = TimeSource.Monotonic.markNow()
    while (restarts < 2) {
        val now = p.positionMs
        if (now != last) {
            longestStill = maxOf(longestStill, since.elapsedNow().inWholeMilliseconds)
            last = now
            since = TimeSource.Monotonic.markNow()
        }
        check(since.elapsedNow().inWholeMilliseconds < END_TIMEOUT_MS) { "stuck at ${now}ms while looping" }
        delay(POLL_MS)
    }
    metric("loop-gap", longestStill, LOOP_GAP_BUDGET_MS)
    check(ended == 0) { "onPlaybackEnded called while looping" }
    check(p.state == AudioPlayerState.PLAYING) { "still playing after a loop: ${p.state}" }
    val trace = trace(p)
    check(trace.take(3) == listOf("loading", "playing", "restart") && trace.drop(3).all { it == "restart" }) {
        "trace ${trace.joinToString(" > ")}, expected loading > playing > restart (> restart)*"
    }
}

private suspend fun Conformance.audioStopRewinds() {
    val p = openedAudio("tone-4s.mp3")
    awaitTrue(ADVANCE_TIMEOUT_MS, "plays past 500 ms") { p.positionMs > HALF_SECOND_MS }
    p.stop()
    check(p.state == AudioPlayerState.PAUSED && p.positionMs == 0L) {
        "stop(): paused at 0 at once, got ${p.state} at ${p.positionMs}ms"
    }
    delay(SETTLE_MS)
    check(p.positionMs == 0L) { "stop() stays at 0, got ${p.positionMs}ms" }
    audioStill(p, "stopped")
    p.play()
    audioAdvancing(p, "play after stop")
    check(p.positionMs < RESUME_WINDOW_MS) { "plays from the start, at ${p.positionMs}ms" }
    expectTrace(p, "loading", "playing", "paused", "playing")
}

private suspend fun Conformance.audioRate() {
    val p = audioPlayer()
    p.setRate(2f)
    p.play(host.fixtureUri("long-60s.mp4"))
    awaitTrue(OPEN_TIMEOUT_MS, "opens") { p.currentDuration() != null || p.error != null }
    check(p.error == null) { "failed to open: ${p.error}" }
    check(p.rate == 2f) { "rate set before open is kept: ${p.rate}" }
    audioAdvancing(p, "playback at 2x")
    delay(HALF_SECOND_MS)

    suspend fun edge(): Pair<Long, TimeSource.Monotonic.ValueTimeMark> {
        val before = p.positionMs
        awaitTrue(ADVANCE_TIMEOUT_MS, "position changes") { p.positionMs != before }
        return p.positionMs to TimeSource.Monotonic.markNow()
    }
    val (p1, t1) = edge()
    delay(RATE_WINDOW_MS)
    val (p2, t2) = edge()
    val ratio = (p2 - p1).toDouble() / (t2 - t1).inWholeMilliseconds
    metrics += "rate-2x=${(ratio * 1000).toLong() / 1000.0}"
    check(abs(ratio - 2.0) <= RATE_TOLERANCE) { "advanced ${p2 - p1}ms in ${(t2 - t1).inWholeMilliseconds}ms at 2x" }
}

private suspend fun Conformance.audioReopen() {
    val p = openedAudio("tone-4s.wav")
    audioAdvancing(p, "first source")
    p.play(host.fixtureUri("audio-only-3s.m4a"))
    check(p.state == AudioPlayerState.BUFFERING && p.positionMs == 0L) {
        "a new play(url) resets at once: ${p.state} at ${p.positionMs}ms"
    }
    awaitTrue(OPEN_TIMEOUT_MS, "second source opens") { p.currentDuration() != null || p.error != null }
    check(p.error == null) { "second source failed: ${p.error}" }
    check(p.durationMs in AAC_DURATION_MS - DURATION_SLACK_BEFORE_MS..AAC_DURATION_MS + DURATION_SLACK_AFTER_MS) {
        "the second source's duration, got ${p.durationMs}ms"
    }
    audioAdvancing(p, "second source")
    expectTrace(p, "loading", "playing", "loading", "playing")
}

private suspend fun Conformance.audioError(
    uri: String,
    what: String,
    kind: String,
    budgetMs: Long,
) {
    val p = audioPlayer()
    var reported = 0
    var message: String? = null
    p.setOnErrorListener {
        reported++
        message = it
    }
    p.play(uri)
    metric(
        "error-$what".replace(' ', '-'),
        awaitTrue(ERROR_TIMEOUT_MS, "$what reports an error") { p.error != null },
        budgetMs,
    )
    check(p.state == AudioPlayerState.IDLE) { "$what: idle after the error, got ${p.state}" }
    check(p.currentPosition() == null && p.currentDuration() == null) { "$what: no position or duration" }
    awaitTrue(SETTLE_MS, "the error listener is called") { reported > 0 }
    p.play()
    p.seekTo(HALF_SECOND_MS)
    delay(SETTLE_MS)
    check(reported == 1) { "$what: error listener called $reported times" }
    check(!message.isNullOrEmpty()) { "$what: the listener gets a message" }
    check(p.state == AudioPlayerState.IDLE) { "$what: commands after the error do nothing, got ${p.state}" }
    expectTrace(p, "loading", "error:$kind")
}

private const val AAC_DURATION_MS = 3_000L
private const val TONE_DURATION_MS = 4_000L

// Lossy encoders pad the stream (encoder delay, whole frames): MP3 by up to two 1152-sample frames.
private const val DURATION_SLACK_BEFORE_MS = 50L
private const val DURATION_SLACK_AFTER_MS = 100L
private const val FIXTURE_SAMPLE_RATE = 48_000
private const val FIXTURE_CHANNELS = 2
private const val SEEK_TARGET_MS = 1_234L
private const val RESUME_WINDOW_MS = 1_000L
private const val NEAR_END_MS = 400L
private const val HALF_SECOND_MS = 500L

/** A video file in the audio player: its sound plays, its picture is never decoded. */
private suspend fun Conformance.audioOnlyDecoding() {
    val p = openedAudio("long-60s.mp4")
    audioAdvancing(p, "the sound of a video file")
    delay(SETTLE_MS)
    check(p.playback.videoWidth == 0 && p.playback.videoHeight == 0) {
        "no picture: ${p.playback.videoWidth}x${p.playback.videoHeight}"
    }
    val video = p.tracks.filter { it.type == TrackType.VIDEO && it.selected }
    check(video.isEmpty()) { "no video track plays: $video" }
    check(p.error == null) { "no error: ${p.error}" }
}
