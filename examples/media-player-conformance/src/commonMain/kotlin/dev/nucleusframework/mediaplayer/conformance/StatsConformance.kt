package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.VideoPlayerState
import kotlinx.coroutines.delay
import kotlin.time.TimeSource

/**
 * [dev.nucleusframework.mediaplayer.PlaybackStats]: while `long-60s.mp4` (30 fps) plays, frames
 * are shown at its rate and hardly any dropped, with media buffered ahead; paused, none are shown;
 * a new open counts from zero.
 */
internal val statsScenarios: List<PlayerConformance.Scenario> =
    listOf(
        PlayerConformance.Scenario("stats") { stats() },
        PlayerConformance.Scenario("buffered-ranges") { bufferedRanges() },
    )

private suspend fun Conformance.bufferedRanges() {
    val player = opened("long-60s.mp4", InitialPlayerState.PAUSE)
    expectBufferedPlayhead(player, 0.0)
    val target = 20.015
    player.seekTo(sliderFor(player, target))
    expectBufferedPlayhead(player, target)
    check(!player.isPlaying) { "the buffered seek resumed playback" }
    player.play()
    expectAdvancing(player, "playback after the buffered seek")
}

private suspend fun Conformance.expectBufferedPlayhead(
    player: VideoPlayerState,
    position: Double,
) {
    awaitTrue(OPEN_TIMEOUT_MS, "buffered playhead at $position") {
        player.isBufferedRangeSupported &&
            exactly(player.currentTime, position) &&
            player.bufferedRanges.any { player.currentTime in it }
    }
    val ranges = player.bufferedRanges
    check(ranges.all { it.start >= 0.0 && it.start < it.end && it.end <= player.duration }) {
        "buffer outside the media timeline: $ranges, duration ${player.duration}"
    }
    check(ranges.zipWithNext().all { (first, next) -> first.end < next.start }) { "overlapping spans: $ranges" }
    val end = ranges.first { player.currentTime in it }.end
    val expected = (end / player.duration * 1000).toFloat()
    check(kotlin.math.abs(player.bufferedSliderPos - expected) < 0.01f) { "buffer indicator for $ranges" }
}

private const val FPS = 30.0
private const val SAMPLE_MS = 2_000L

// Chrome counts the frames it decodes ahead at open (getVideoPlaybackQuality), not only the first one shown.
private const val AT_OPEN = 8

private suspend fun Conformance.stats() {
    val p = opened("long-60s.mp4", InitialPlayerState.PAUSE)
    val opened = p.stats
    check(opened.renderedFrames <= AT_OPEN) {
        "paused at open: the first frame shown (and a few decoded ahead), got $opened"
    }
    p.play()
    expectAdvancing(p, "playback")
    delay(SETTLE_MS)
    val s1 = p.stats
    val mark = TimeSource.Monotonic.markNow()
    delay(SAMPLE_MS)
    val s2 = p.stats
    val elapsed = mark.elapsedNow().inWholeMilliseconds
    val shown = s2.renderedFrames - s1.renderedFrames
    val dropped = s2.droppedFrames - s1.droppedFrames
    val expected = elapsed * FPS / 1000
    metrics +=
        "frames=$shown in ${elapsed}ms (expected ${expected.toLong()}), dropped=$dropped, ahead=${s2.bufferedAheadMs}ms"
    check(shown + dropped in (expected * 0.75).toLong()..(expected * 1.25).toLong()) {
        "frames shown + dropped at the media's rate: $shown + $dropped in ${elapsed}ms, expected about ${expected.toLong()}"
    }
    check(dropped <= expected / 10) { "hardly any frame dropped: $dropped of ${expected.toLong()}" }
    check(s2.bufferedAheadMs > 0) { "media buffered ahead while playing: $s2" }
    p.pause()
    delay(SETTLE_MS)
    val s3 = p.stats
    delay(STILL_MS)
    val s4 = p.stats
    check(s4.renderedFrames - s3.renderedFrames <= 1) { "paused: no frame shown, $s3 -> $s4" }
    p.openUri(host.fixtureUri("colors-6s.mp4"), InitialPlayerState.PAUSE)
    awaitTrue(OPEN_TIMEOUT_MS, "the next media opens") { p.hasMedia }
    check(p.stats.renderedFrames <= AT_OPEN) { "a new open counts from zero: ${p.stats}" }
}
