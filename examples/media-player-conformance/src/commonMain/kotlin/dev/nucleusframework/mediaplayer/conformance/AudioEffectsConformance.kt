package dev.nucleusframework.mediaplayer.conformance

import kotlin.time.TimeSource

/**
 * Audio effects of `MediaPlaybackState`: `skipSilence` on `silence-gap-8s.wav` (one second of
 * tone, six of silence, one of tone) plays to its end in well under its 8 s.
 */
internal val audioEffectScenarios: List<PlayerConformance.Scenario> =
    listOf(PlayerConformance.Scenario("audio-skip-silence") { audioSkipSilence() })

private const val SILENCE_FIXTURE_MS = 8_000L

// 8 s of media: with 6 s of silence skipped (ExoPlayer keeps a fraction of it), well under 8 s.
private const val SKIPPED_PLAYBACK_BUDGET_MS = 6_500L

/** Only ExoPlayer skips silences. */
private val ConformanceHost.skipsSilence: Boolean get() = platform.startsWith("android")

private suspend fun Conformance.audioSkipSilence() {
    if (!host.skipsSilence) return skip("DEVIATION no silence skipping on ${host.platform}")
    val p = audioPlayer()
    p.playback.skipSilence = true
    var ended = 0
    p.playback.onPlaybackEnded = { ended++ }
    val mark = TimeSource.Monotonic.markNow()
    p.play(host.fixtureUri("silence-gap-8s.wav"))
    // From the first advance: opening a WAV takes a second on some phones.
    var started: kotlin.time.TimeMark? = null
    awaitTrue(SILENCE_FIXTURE_MS + OPEN_TIMEOUT_MS, "reaches the end (error=${p.error})") {
        if (started == null && p.positionMs > 0) started = TimeSource.Monotonic.markNow()
        ended > 0 || p.error != null
    }
    check(p.error == null) { "plays: ${p.error}" }
    val playedMs = started?.elapsedNow()?.inWholeMilliseconds ?: mark.elapsedNow().inWholeMilliseconds
    metric("silence-skipped-playback", playedMs, SKIPPED_PLAYBACK_BUDGET_MS)
}
