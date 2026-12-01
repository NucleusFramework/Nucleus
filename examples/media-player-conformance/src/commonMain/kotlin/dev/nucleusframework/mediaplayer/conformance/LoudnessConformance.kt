package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.EqualizerBand
import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi
import dev.nucleusframework.mediaplayer.audio.AudioPlayer
import kotlinx.coroutines.delay
import kotlin.math.abs

/**
 * Loudness and equalizer, measured on the output (the level after the effects, from the engine):
 * `long-60s.mp4`'s 440 Hz tone gains about 6 dB with `loudnessGainDb = 6`, loses most of 12 dB
 * with a -12 dB band on 440 Hz, and keeps its level with the same band on 5 kHz.
 */
internal val loudnessScenarios: List<PlayerConformance.Scenario> =
    listOf(PlayerConformance.Scenario("audio-loudness-equalizer") { loudnessEqualizer() })

private const val SETTLE_EFFECT_MS = 700L
private const val SAMPLES = 8
private const val SAMPLE_GAP_MS = 60L

@OptIn(InternalMediaPlayerApi::class)
private suspend fun Conformance.level(p: AudioPlayer): Float? {
    delay(SETTLE_EFFECT_MS)
    val values = mutableListOf<Float>()
    repeat(SAMPLES) {
        p.playback.outputLevelDb?.let { values += it }
        delay(SAMPLE_GAP_MS)
    }
    return values.takeIf { it.isNotEmpty() }?.sorted()?.let { it[it.size / 2] }
}

@OptIn(InternalMediaPlayerApi::class)
private suspend fun Conformance.loudnessEqualizer() {
    val p = audioPlayer()
    p.play(host.fixtureUri("long-60s.mp4"))
    awaitTrue(OPEN_TIMEOUT_MS, "plays (error=${p.error})") { p.positionMs > 0 || p.error != null }
    check(p.error == null) { "plays: ${p.error}" }
    // An engine that can measure starts measuring once an effect is set: a flat one first.
    p.playback.equalizer = listOf(EqualizerBand(1_000f, 0f))
    val flat = level(p) ?: return skip("the output level is not measurable on ${host.platform}")
    p.playback.loudnessGainDb = 6f
    val louder = level(p) ?: error("level lost")
    p.playback.loudnessGainDb = 0f
    p.playback.equalizer = listOf(EqualizerBand(440f, -12f))
    val cut = level(p) ?: error("level lost")
    p.playback.equalizer = listOf(EqualizerBand(5_000f, -12f))
    val elsewhere = level(p) ?: error("level lost")
    p.playback.equalizer = emptyList()
    metrics += "flat=${flat}dB louder=${louder}dB cut440=${cut}dB cut5k=${elsewhere}dB"
    check(abs(louder - flat - 6f) <= 1.5f) { "+6 dB of loudness: ${louder - flat} dB" }
    check(flat - cut >= 8f) { "a -12 dB band on the tone lowers it: ${flat - cut} dB" }
    check(abs(elsewhere - flat) <= 2f) { "a band far from the tone leaves it: ${elsewhere - flat} dB" }
}
