package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.RepeatMode
import kotlinx.coroutines.delay
import kotlin.time.TimeSource

/**
 * Playlists: the next item starts at the end of the previous one (prepared ahead: near gapless),
 * navigation lands on the first frame of the item, repeat and shuffle follow the contract.
 */
internal val playlistScenarios: List<PlayerConformance.Scenario> =
    listOf(
        PlayerConformance.Scenario("playlist-advances") { playlistAdvances() },
        PlayerConformance.Scenario("playlist-gapless") { playlistGapless() },
        PlayerConformance.Scenario("playlist-navigation") { playlistNavigation() },
        PlayerConformance.Scenario("playlist-repeat-all") { playlistRepeatAll() },
        PlayerConformance.Scenario("playlist-shuffle") { playlistShuffle() },
        PlayerConformance.Scenario("playlist-audio-gapless") { playlistAudioGapless() },
    )

private fun Conformance.items(vararg fixtures: String): List<MediaItem> =
    fixtures.map {
        MediaItem(host.fixtureUri(it))
    }

private suspend fun Conformance.playlistAdvances() {
    val p = player()
    var ended = 0
    val changes = mutableListOf<Int>()
    p.onPlaybackEnded = { ended++ }
    p.onItemChanged = { changes += it }
    p.setPlaylist(items("portrait-2s.mp4", "video-only-3s.mp4"))
    awaitTrue(OPEN_TIMEOUT_MS, "opens") { p.hasMedia || p.error != null }
    check(p.error == null) { "failed to open: ${p.error}" }
    // How long the picture stands still across the switch (with a read-back), the position otherwise.
    var longestStill = 0L
    var last: Any? = null
    var since = TimeSource.Monotonic.markNow()
    while (p.currentIndex == 0 || p.currentTime < 0.5) {
        val now: Any? = if (hasReadBack) frame(p) else p.currentIndex to p.currentTime
        if (now != null && now != last) {
            longestStill = maxOf(longestStill, since.elapsedNow().inWholeMilliseconds)
            last = now
            since = TimeSource.Monotonic.markNow()
        }
        check(since.elapsedNow().inWholeMilliseconds < END_TIMEOUT_MS) { "stuck at $now (item ${p.currentIndex})" }
        delay(POLL_MS)
    }
    // A change of resolution reconfigures the decoder: measured, its budget is the open's.
    metric("format-change-item-gap", longestStill, OPEN_BUDGET_MS)
    check(p.isPlaying) { "the next item plays" }
    check(p.duration in 2.95..3.1) { "the second item's duration, got ${p.duration}" }
    awaitTrue(END_TIMEOUT_MS, "the playlist ends") { ended > 0 }
    delay(SETTLE_MS)
    check(ended == 1) { "onPlaybackEnded called $ended times" }
    check(changes == listOf(1)) { "onItemChanged $changes" }
    expectFrame(p, 3 * FIXTURE_FPS - 1, "last frame of the last item")
    expectTrace(p, "loading", "playing", "item:1", "paused", "ended")
}

/**
 * The near-gapless switch between two items of the same format, the case a decoder can bridge
 * without reconfiguring (a change of resolution reconfigures it, on every engine).
 */
private suspend fun Conformance.playlistGapless() {
    val p = player()
    val changes = mutableListOf<Int>()
    p.onItemChanged = { changes += it }
    p.setPlaylist(items("portrait-2s.mp4", "portrait-2s.mp4"))
    awaitTrue(OPEN_TIMEOUT_MS, "opens") { p.hasMedia || p.error != null }
    check(p.error == null) { "failed to open: ${p.error}" }
    var longestStill = 0L
    var last: Any? = null
    var since = TimeSource.Monotonic.markNow()
    while (changes.isEmpty() || p.currentTime < 0.5) {
        val now: Any? = if (hasReadBack) frame(p) else p.currentIndex to p.currentTime
        if (now != null && now != last) {
            longestStill = maxOf(longestStill, since.elapsedNow().inWholeMilliseconds)
            last = now
            since = TimeSource.Monotonic.markNow()
        }
        check(since.elapsedNow().inWholeMilliseconds < END_TIMEOUT_MS) { "stuck at $now (item ${p.currentIndex})" }
        delay(POLL_MS)
    }
    metric("same-format-item-gap", longestStill, ITEM_GAP_BUDGET_MS)
    expectTrace(p, "loading", "playing", "item:1")
}

private suspend fun Conformance.playlistNavigation() {
    val p = player()
    p.setPlaylist(
        items("colors-6s.mp4", "portrait-2s.mp4", "long-60s.mp4"),
        initializeplayerState = InitialPlayerState.PAUSE,
    )
    awaitTrue(OPEN_TIMEOUT_MS, "opens") { p.hasMedia || p.error != null }
    expectFrame(p, 0, "first frame of item 0")
    p.next()
    check(p.currentIndex == 1 && p.isLoading) {
        "next(): item 1 loading at once, got ${p.currentIndex} loading=${p.isLoading}"
    }
    awaitTrue(OPEN_TIMEOUT_MS, "item 1 opens") { p.hasMedia }
    check(!p.isPlaying) { "next() keeps paused" }
    check(p.duration < 2.1) { "item 1 is the 2 s clip, got ${p.duration}" }
    expectFrame(p, 0, "first frame of item 1")
    p.skipTo(2)
    awaitTrue(OPEN_TIMEOUT_MS, "item 2 opens") { p.hasMedia && p.currentIndex == 2 }
    expectFrame(p, 0, "first frame of item 2")
    p.seekTo(sliderFor(p, 10.0))
    expectFrame(p, frameAt(10.0), "frame of 10 s in item 2")
    p.previous()
    check(p.currentIndex == 2 && p.currentTime == 0.0) { "previous() past the first seconds restarts the item" }
    expectFrame(p, 0, "item 2 restarted")
    p.previous()
    check(p.currentIndex == 1) { "previous() in the first seconds goes to item 1, got ${p.currentIndex}" }
    awaitTrue(OPEN_TIMEOUT_MS, "item 1 opens again") { p.hasMedia }
    expectFrame(p, 0, "first frame of item 1 again")
    expectTrace(p, "loading", "paused", "loading", "paused", "loading", "paused", "loading", "paused")
}

private suspend fun Conformance.playlistRepeatAll() {
    val p = player()
    val changes = mutableListOf<Int>()
    p.onItemChanged = { changes += it }
    p.repeatMode = RepeatMode.ALL
    p.setPlaylist(items("portrait-2s.mp4", "rotated-2s.mp4"))
    awaitTrue(END_TIMEOUT_MS * 2, "wraps back to the first item") { changes.size >= 2 }
    check(changes.take(2) == listOf(1, 0)) { "items $changes" }
    check(p.isPlaying) { "still playing after the wrap" }
}

private suspend fun Conformance.playlistShuffle() {
    val p = player()
    var ended = 0
    val played = mutableListOf<Int>()
    p.onPlaybackEnded = { ended++ }
    p.onItemChanged = { played += it }
    p.shuffle = true
    p.setPlaylist(
        items(
            "portrait-2s.mp4",
            "rotated-2s.mp4",
            "colors-2s.wmv".takeIf { host.platform == "windows" } ?: "portrait-2s.mp4",
        ),
    )
    awaitTrue(END_TIMEOUT_MS * 3, "the shuffled playlist ends") { ended > 0 || p.error != null }
    check(p.error == null) { "failed: ${p.error}" }
    val order = listOf(0) + played
    check(order.sorted() == listOf(0, 1, 2)) { "each item once, played $order" }
}

private suspend fun Conformance.playlistAudioGapless() {
    val p = audioPlayer()
    val changes = mutableListOf<Int>()
    p.onItemChanged = { changes += it }
    p.play(items("tone-4s.wav", "tone-4s.flac"))
    awaitTrue(OPEN_TIMEOUT_MS, "opens") { p.currentDuration() != null || p.error != null }
    check(p.error == null) { "failed to open: ${p.error}" }
    // The position across the switch: the longest time it stands still.
    var longestStill = 0L
    var last = -1L
    var since = TimeSource.Monotonic.markNow()
    while (changes.isEmpty() || p.positionMs < 500) {
        val now = p.positionMs + p.currentIndex * 100_000L
        if (now != last) {
            longestStill = maxOf(longestStill, since.elapsedNow().inWholeMilliseconds)
            last = now
            since = TimeSource.Monotonic.markNow()
        }
        check(since.elapsedNow().inWholeMilliseconds < END_TIMEOUT_MS) {
            "stuck at ${p.positionMs} ms (item ${p.currentIndex})"
        }
        delay(POLL_MS)
    }
    metric("audio-item-gap", longestStill, ITEM_GAP_BUDGET_MS)
    check(changes == listOf(1)) { "onItemChanged $changes" }
    expectTrace(p, "loading", "playing", "item:1")
}

private const val ITEM_GAP_BUDGET_MS = 500L
