package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.AdaptiveFormat
import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.VideoPlayerState
import kotlinx.coroutines.delay

/**
 * HLS (`hls-*.m3u8`): `colors-6s.mp4`'s numbered frames as three 2 s fMP4 segments, served over
 * HTTP by each runner. The same contract as a file: exact positions, the frame containing a seek
 * target on screen (across segments), one end, loops, errors; and a live playlist (no end) is an
 * unbounded stream.
 */
internal val hlsScenarios: List<PlayerConformance.Scenario> =
    listOf(
        PlayerConformance.Scenario("mime-hls") { signedManifestPlays(SIGNED_HLS, AdaptiveFormat.HLS) },
        PlayerConformance.Scenario("hls-open-plays") { streamOpenPlays(VOD) },
        PlayerConformance.Scenario("hls-seek-frame-exact") { streamSeekFrameExact(VOD) },
        PlayerConformance.Scenario("hls-end-stops-once") { streamEndStopsOnce(VOD) },
        PlayerConformance.Scenario("hls-loop") { hlsLoop() },
        PlayerConformance.Scenario("hls-live") { hlsLive() },
        PlayerConformance.Scenario("hls-playlist-404") { streamManifestMissing("missing.m3u8") },
        PlayerConformance.Scenario("hls-segment-404") { streamSegmentMissing(BROKEN, host.skipsMissingSegments) },
    )

// The master playlist (FRAME-RATE, CODECS) over the ended media playlist, as streams are published.
private const val VOD = "hls.m3u8"
private const val LIVE = "hls-live.m3u8"
private const val BROKEN = "hls-broken.m3u8"
private const val HLS_DURATION_S = 6.0
private const val HLS_DURATION_MAX_S = 6.05

/** Opens the manifest [playlist] (HLS, DASH, …) over HTTP. */
internal suspend fun Conformance.openedStream(
    playlist: String,
    initial: InitialPlayerState = InitialPlayerState.PLAY,
    format: AdaptiveFormat? = null,
): VideoPlayerState? {
    val authenticated = format != null && host.checksHeaders
    val path = if (authenticated) AUTH_PREFIX + playlist else playlist
    val uri = host.httpFixtureUri(path) ?: return null.also { skip("no HTTP server") }
    val p = player()
    if (format == null) {
        p.openUri(uri, initial)
    } else {
        val headers = if (authenticated) mapOf(AUTH_HEADER to AUTH_TOKEN) else emptyMap()
        p.openUri(uri, format, headers, initial)
    }
    check(p.isLoading && !p.hasMedia) { "openUri: loading at once" }
    val ms = awaitTrue(OPEN_TIMEOUT_MS, "$playlist opens (error=${p.error})") { p.hasMedia || p.error != null }
    check(p.error == null) { "$playlist failed to open: ${p.error}" }
    metric("open", ms, OPEN_BUDGET_MS)
    return p
}

/** An opaque manifest must reach its relative media segments and decode video past the first one. */
internal suspend fun Conformance.signedManifestPlays(
    manifest: String,
    format: AdaptiveFormat,
) {
    val player = openedStream(manifest, format = format) ?: return
    awaitTrue(END_TIMEOUT_MS, "decoded video in the second segment") {
        player.error != null || (player.currentTime > 2.5 && player.stats.renderedFrames > 0)
    }
    check(player.error == null) { "$manifest: ${player.error}" }
    check(player.duration in HLS_DURATION_S..HLS_DURATION_MAX_S) { "duration ${player.duration}" }
    check(player.metadata.width == 320 && player.metadata.height == 240) { "video dimensions ${player.metadata}" }
}

/** [manifest]: `colors-6s.mp4`'s 320x240 numbered frames as three 2 s segments. */
internal suspend fun Conformance.streamOpenPlays(manifest: String) {
    val p = openedStream(manifest) ?: return
    check(p.isPlaying) { "plays after an open with PLAY" }
    val firstFrame = awaitTrue(FRAME_TIMEOUT_MS, "a frame is shown") { frame(p) != null || !hasReadBack }
    if (hasReadBack) metric("first-frame-after-ready", firstFrame, FIRST_FRAME_BUDGET_MS)
    metric("play-start", expectAdvancing(p, "playback"), PLAY_BUDGET_MS)
    check(p.metadata.width == 320 && p.metadata.height == 240) { "size ${p.metadata.width}x${p.metadata.height}" }
    metrics += "duration=${(p.duration * 1000).toLong()}ms"
    check(p.duration in HLS_DURATION_S..HLS_DURATION_MAX_S) { "duration ${p.duration}, the manifest says 6 s" }
    // Across a segment boundary (2 s) without a stall.
    awaitTrue(END_TIMEOUT_MS, "plays into the second segment") { p.currentTime > 2.5 }
    expectTrace(p, "loading", "playing")
}

/** [targets]: inside a later segment, between key frames, back to the first one, on a boundary. */
internal suspend fun Conformance.streamSeekFrameExact(
    manifest: String,
    targets: List<Double> = listOf(3.5, 5.1, 0.7, 2.0, 4.0333),
) {
    val p = openedStream(manifest, InitialPlayerState.PAUSE) ?: return
    expectFrame(p, 0, "first frame")
    for (target in targets) {
        p.seekTo(sliderFor(p, target))
        check(exactly(p.currentTime, target)) { "seekTo($target) reports ${ms(p.currentTime)} at once" }
        val ms = expectFrame(p, frameAt(target), "frame of ${ms(target)}")
        if (hasReadBack) metric("seek-paused-to-frame", ms, SEEK_BUDGET_MS)
        check(exactly(p.currentTime, target)) { "after the seek to ${ms(target)} the position is ${ms(p.currentTime)}" }
        expectStill(p, "paused after the seek to ${ms(target)}")
    }
    expectTrace(p, "loading", "paused")
}

internal suspend fun Conformance.streamEndStopsOnce(manifest: String) {
    val p = openedStream(manifest) ?: return
    var ended = 0
    p.onPlaybackEnded = { ended++ }
    expectAdvancing(p, "playback")
    p.seekTo(sliderFor(p, p.duration - 0.6))
    awaitTrue(END_TIMEOUT_MS, "reaches the end") { ended > 0 }
    delay(SETTLE_MS)
    check(ended == 1) { "onPlaybackEnded called $ended times" }
    check(!p.isPlaying) { "not playing at the end" }
    check(p.currentTime == p.duration) { "position at the end ${ms(p.currentTime)}, duration ${ms(p.duration)}" }
    expectFrame(p, 6 * FIXTURE_FPS - 1, "last frame stays on screen")
    expectTrace(p, "loading", "playing", "paused", "ended")
}

private suspend fun Conformance.hlsLoop() {
    val p = openedStream(VOD) ?: return
    p.loop = true
    var ended = 0
    var restarts = 0
    p.onPlaybackEnded = { ended++ }
    p.onRestart = { restarts++ }
    expectAdvancing(p, "playback")
    p.seekTo(sliderFor(p, p.duration - 0.6))
    awaitTrue(END_TIMEOUT_MS, "loops") { restarts > 0 }
    expectAdvancing(p, "after the loop")
    check(p.currentTime < 2.0) { "restarts from the beginning, at ${ms(p.currentTime)}" }
    check(ended == 0) { "onPlaybackEnded called while looping" }
    check(p.isPlaying) { "still playing after a loop" }
    expectTrace(p, "loading", "playing", "restart")
}

private suspend fun Conformance.hlsLive() {
    val p = openedStream(LIVE) ?: return
    val playback = p.playback
    check(p.duration == 0.0) { "a live stream has no duration, got ${ms(p.duration)}" }
    check(p.isPlaying) { "plays after an open with PLAY" }
    expectAdvancing(p, "live playback")
    if (hasReadBack) {
        awaitTrue(FRAME_TIMEOUT_MS, "the live picture moves (frame ${frame(p)})") { (frame(p) ?: 0) > 0 }
    }
    awaitTrue(
        TRACK_WINDOW_TIMEOUT_MS,
        "a live stream reports its window (${playback.seekableStartMs}..${playback.seekableEndMs})",
    ) {
        playback.isLive && playback.seekableEndMs - playback.seekableStartMs >= MIN_WINDOW_MS
    }
    metrics += "live-window=${playback.seekableStartMs}..${playback.seekableEndMs}ms"
    // The DVR: a seek within the window lands exactly, on its frame.
    p.pause()
    val target = playback.seekableStartMs + DVR_OFFSET_MS
    playback.seekToMillis(target)
    check(playback.positionMs == target) { "a seek in the window reports the target at once: ${playback.positionMs}" }
    if (host.seeksLiveToSegments) {
        notes += "DEVIATION Media Foundation seeks a live stream to the start of a segment"
        expectFrame(
            p,
            frameAt((target / SEGMENT_MS * SEGMENT_MS) / 1000.0),
            "first frame of the segment of ${target}ms",
        )
    } else {
        expectFrame(p, frameAt(target / 1000.0), "frame of ${target}ms in the live window")
    }
    check(playback.positionMs == target) { "the seek lands on ${target}ms, got ${playback.positionMs}" }
    check(p.error == null) { "no error while live: ${p.error}" }
}

/** Media Foundation seeks a live HLS stream to segment boundaries, not to the frame. */
private val ConformanceHost.seeksLiveToSegments: Boolean get() = platform == "windows"

private const val SEGMENT_MS = 2_000L
private const val TRACK_WINDOW_TIMEOUT_MS = 8_000L
private const val MIN_WINDOW_MS = 3_000L
private const val DVR_OFFSET_MS = 1_200L

internal suspend fun Conformance.streamManifestMissing(manifest: String) {
    val uri = host.httpFixtureUri(manifest) ?: return skip("no HTTP server")
    val p = player()
    p.openUri(uri)
    metric(
        "error-playlist-404",
        awaitTrue(ERROR_TIMEOUT_MS, "a missing playlist reports an error") {
            p.error != null
        },
        ERROR_HTTP_BUDGET_MS,
    )
    check(!p.hasMedia && !p.isLoading && !p.isPlaying) {
        "hasMedia=${p.hasMedia} isLoading=${p.isLoading} isPlaying=${p.isPlaying}"
    }
    expectTrace(p, "loading", "error:SourceError")
}

/**
 * Media Foundation's HLS and DASH sources fetch segments with their own HTTP stack and report nothing when
 * one fails: it plays over the gap to the end. The one deviation from the contract there; see
 * `docs/internals/media-player.md`.
 */
internal val ConformanceHost.skipsMissingSegments: Boolean get() = platform == "windows"

/**
 * The second segment of [manifest] does not exist. When the player fetches it depends on how far
 * it buffers ahead: during playback (Android) or before the first frame (the browser).
 * [skipsMissing]: the platform plays over the gap (a deviation).
 */
internal suspend fun Conformance.streamSegmentMissing(
    manifest: String,
    skipsMissing: Boolean,
) {
    val uri = host.httpFixtureUri(manifest) ?: return skip("no HTTP server")
    val p = player()
    var ended = 0
    p.onPlaybackEnded = { ended++ }
    p.openUri(uri)
    awaitTrue(ERROR_TIMEOUT_MS, "a missing segment reports an error") { p.error != null || ended > 0 }
    if (skipsMissing) {
        notes += "DEVIATION Media Foundation plays over a missing segment without an error"
        check(p.error == null && ended == 1) { "Windows: plays over the gap to the end, error=${p.error} ended=$ended" }
        return
    }
    check(ended == 0) { "the end was reached instead of an error" }
    check(!p.hasMedia && !p.isLoading && !p.isPlaying) {
        "hasMedia=${p.hasMedia} isLoading=${p.isLoading} isPlaying=${p.isPlaying}"
    }
    delay(TRACE_SETTLE_MS)
    val trace = trace(p)
    check(
        trace == listOf("loading", "error:SourceError") || trace == listOf("loading", "playing", "error:SourceError"),
    ) {
        "trace ${trace.joinToString(" > ")}, expected loading (> playing) > error:SourceError"
    }
}
