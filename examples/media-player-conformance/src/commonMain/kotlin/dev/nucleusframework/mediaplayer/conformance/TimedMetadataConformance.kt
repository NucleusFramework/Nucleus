package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.DefaultVideoPlayerState
import dev.nucleusframework.mediaplayer.TimedMetadata

/**
 * Timed metadata, on `dash-events.mpd`: an `EventStream` of three markers ("one" at 1 s, "two" at
 * 2.5 s, "three" at 4 s, 500 ms each). Each arrives once, in order, when playback reaches it.
 */
internal val timedMetadataScenarios: List<PlayerConformance.Scenario> =
    listOf(PlayerConformance.Scenario("timed-metadata") { timedMetadata() })

private const val SCHEME = "urn:nucleus:conformance"

// When an event is delivered after its time: position polling and the main thread's hop.
private const val LATE_MS = 400L
private const val EARLY_MS = 100L

// The published position trails playback by up to one poll (100 ms) and the callback's hop.
private const val POSITION_LAG_MS = 250L

/** Media Foundation exposes no stream events to an IMFMediaEngine. */
private val ConformanceHost.deliversTimedMetadata: Boolean get() = platform != "windows"

private data class Received(
    val event: TimedMetadata,
    val atMs: Long,
)

private suspend fun Conformance.timedMetadata() {
    if (!host.deliversTimedMetadata) return skip("DEVIATION no timed metadata from Media Foundation")
    val received = mutableListOf<Received>()
    val p = openedStream("dash-events.mpd", dev.nucleusframework.mediaplayer.InitialPlayerState.PAUSE) ?: return
    val playback = (p as? DefaultVideoPlayerState)?.playback ?: return skip("not a DefaultVideoPlayerState")
    playback.onTimedMetadata = { received += Received(it, playback.positionMs) }
    p.play()
    awaitTrue(END_TIMEOUT_MS, "three events arrive (${received.map { it.event.data }})") { received.size >= 3 }
    metrics += "events=" + received.joinToString { "${it.event.data}@${it.event.presentationTimeMs}/${it.atMs}ms" }
    check(received.map { it.event.data } == listOf("one", "two", "three")) { "in order, once each: $received" }
    for ((r, at) in received.zip(listOf(1_000L, 2_500L, 4_000L))) {
        check(r.event.schemeIdUri == SCHEME && r.event.value == "marker") { "scheme and value: ${r.event}" }
        check(r.event.durationMs == 500L) { "duration 500 ms: ${r.event}" }
        check(r.event.presentationTimeMs in (at - EARLY_MS)..(at + LATE_MS)) {
            "${r.event.data} starts at ${at}ms, reported ${r.event.presentationTimeMs}ms"
        }
        check(r.atMs in (at - POSITION_LAG_MS)..(at + LATE_MS)) {
            "${r.event.data} delivered when playback reaches ${at}ms, at position ${r.atMs}ms"
        }
    }
    p.pause()
}
