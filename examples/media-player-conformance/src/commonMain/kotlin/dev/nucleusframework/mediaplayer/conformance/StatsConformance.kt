package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.InitialPlayerState
import kotlinx.coroutines.delay
import kotlin.time.TimeSource

/**
 * [dev.nucleusframework.mediaplayer.PlaybackStats]: while `long-60s.mp4` (30 fps) plays, frames
 * are shown at its rate and hardly any dropped, with media buffered ahead; paused, none are shown;
 * a new open counts from zero.
 */
internal val statsScenarios: List<PlayerConformance.Scenario> =
    listOf(PlayerConformance.Scenario("stats") { stats() })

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
