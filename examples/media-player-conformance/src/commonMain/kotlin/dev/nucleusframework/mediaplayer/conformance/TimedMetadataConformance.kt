package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.DefaultVideoPlayerState
import dev.nucleusframework.mediaplayer.ID3_SCHEME
import dev.nucleusframework.mediaplayer.TimedMetadata

/**
 * Timed metadata: three markers ("one" at 1 s, "two" at 2.5 s, "three" at 4 s), as a DASH
 * `EventStream` (`dash-events.mpd`, 500 ms each) and as HLS timed ID3 (`hls-id3.m3u8`: an `emsg`
 * box carrying an ID3 TXXX frame "nucleus" in each fMP4 segment). Each arrives once, in order,
 * when playback reaches it.
 */
internal val timedMetadataScenarios: List<PlayerConformance.Scenario> =
    listOf(
        PlayerConformance.Scenario("timed-metadata") {
            timedMetadata("dash-events.mpd", SCHEME, "marker", id = null, durationMs = 500L)
        },
        PlayerConformance.Scenario("timed-metadata-hls-id3") {
            timedMetadata("hls-id3.m3u8", ID3_SCHEME, "TXXX", id = "nucleus", durationMs = 0L)
        },
    )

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

/** [id]: checked when given; [durationMs]: 0 where the format carries none (ID3). */
private suspend fun Conformance.timedMetadata(
    manifest: String,
    scheme: String,
    value: String,
    id: String?,
    durationMs: Long,
) {
    if (!host.deliversTimedMetadata) return skip("DEVIATION no timed metadata from Media Foundation")
    val received = mutableListOf<Received>()
    val p = openedStream(manifest, dev.nucleusframework.mediaplayer.InitialPlayerState.PAUSE) ?: return
    val playback = (p as? DefaultVideoPlayerState)?.playback ?: return skip("not a DefaultVideoPlayerState")
    playback.onTimedMetadata = { received += Received(it, playback.positionMs) }
    p.play()
    awaitTrue(END_TIMEOUT_MS, "three events arrive (${received.map { it.event.data }})") { received.size >= 3 }
    metrics += "events=" + received.joinToString { "${it.event.data}@${it.event.presentationTimeMs}/${it.atMs}ms" }
    check(received.map { it.event.data } == listOf("one", "two", "three")) { "in order, once each: $received" }
    for ((r, at) in received.zip(listOf(1_000L, 2_500L, 4_000L))) {
        check(r.event.schemeIdUri == scheme && r.event.value == value) { "scheme and value: ${r.event}" }
        check(id == null || r.event.id == id) { "id $id: ${r.event}" }
        check(r.event.durationMs == durationMs) { "duration $durationMs ms: ${r.event}" }
        check(r.event.presentationTimeMs in (at - EARLY_MS)..(at + LATE_MS)) {
            "${r.event.data} starts at ${at}ms, reported ${r.event.presentationTimeMs}ms"
        }
        check(r.atMs in (at - POSITION_LAG_MS)..(at + LATE_MS)) {
            "${r.event.data} delivered when playback reaches ${at}ms, at position ${r.atMs}ms"
        }
    }
    p.pause()
}
