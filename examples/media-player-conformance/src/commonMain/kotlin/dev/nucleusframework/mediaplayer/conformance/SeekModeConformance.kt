package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.SeekMode
import dev.nucleusframework.mediaplayer.VideoPlayerState

/**
 * [SeekMode]: on `long-60s.mp4`, whose key frames are every 3 s (frames 0, 90, 180, …), a
 * [SeekMode.CLOSEST_SYNC] seek shows the closest key frame and the position moves to it; back in
 * [SeekMode.EXACT], seeks land on the frame containing the target again.
 */
internal val seekModeScenarios: List<PlayerConformance.Scenario> =
    listOf(
        PlayerConformance.Scenario("seek-closest-sync") { seekClosestSync() },
        PlayerConformance.Scenario("seek-closest-sync-playing") { seekClosestSyncPlaying() },
    )

private const val KEY_FRAME_INTERVAL_S = 3

/**
 * Chrome has no `fastSeek`, and Media Foundation's approximate seek lands near the target (frame
 * 117 for 4 s), not on a key frame, still reporting the target: their seeks stay exact.
 */
private val ConformanceHost.seeksToKeyFrames: Boolean get() = !platform.startsWith("wasm") && platform != "windows"

private fun closestKeyFrame(target: Double): Double =
    kotlin.math.round(target / KEY_FRAME_INTERVAL_S) * KEY_FRAME_INTERVAL_S

private suspend fun Conformance.closestSyncSeek(
    p: VideoPlayerState,
    target: Double,
) {
    p.seekTo(sliderFor(p, target))
    check(exactly(p.currentTime, target)) { "seekTo($target) reports ${ms(p.currentTime)} at once" }
    val landing = if (host.seeksToKeyFrames) closestKeyFrame(target) else target
    val ms = expectFrame(p, frameAt(landing), "frame of the key frame closest to ${ms(target)}")
    if (hasReadBack) metric("seek-closest-sync-to-frame", ms, SEEK_BUDGET_MS)
    awaitTrue(SEEK_BUDGET_MS, "the position moves to the key frame ${ms(landing)} (${ms(p.currentTime)})") {
        exactly(p.currentTime, landing)
    }
}

private suspend fun Conformance.seekClosestSync() {
    if (!host.seeksToKeyFrames) notes += "DEVIATION no key-frame seek on ${host.platform}: CLOSEST_SYNC seeks are exact"
    val p = opened("long-60s.mp4", InitialPlayerState.PAUSE)
    p.seekMode = SeekMode.CLOSEST_SYNC
    // Before, after and past the middle of a key frame interval, and back to the first one.
    for (target in listOf(4.0, 5.0, 10.4, 1.2, 31.6)) {
        closestSyncSeek(p, target)
        expectStill(p, "paused after the seek to ${ms(target)}")
        check(!p.isPlaying) { "a seek does not start playback" }
    }
    p.seekMode = SeekMode.EXACT
    p.seekTo(sliderFor(p, 4.0))
    expectFrame(p, frameAt(4.0), "back in EXACT, the frame of 4000ms")
    check(exactly(p.currentTime, 4.0)) { "back in EXACT, the position is the target: ${ms(p.currentTime)}" }
    expectTrace(p, "loading", "paused")
}

private suspend fun Conformance.seekClosestSyncPlaying() {
    val p = opened("long-60s.mp4")
    p.seekMode = SeekMode.CLOSEST_SYNC
    expectAdvancing(p, "playback")
    val target = 20.0
    p.seekTo(sliderFor(p, target))
    val landing = if (host.seeksToKeyFrames) closestKeyFrame(target) else target
    awaitTrue(SEEK_BUDGET_MS, "plays on from the key frame ${ms(landing)} (${ms(p.currentTime)})") {
        p.currentTime >= landing && p.currentTime < landing + 1.0
    }
    expectAdvancing(p, "playback after the seek")
    check(p.isPlaying && p.error == null) { "plays on: ${p.error}" }
    expectTrace(p, "loading", "playing")
}
