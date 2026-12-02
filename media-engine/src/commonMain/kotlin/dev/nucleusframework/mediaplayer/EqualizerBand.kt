package dev.nucleusframework.mediaplayer

/**
 * One band of [MediaPlaybackState.equalizer]: a peaking filter centred on [frequencyHz] (about an
 * octave wide) that raises or lowers it by [gainDb].
 */
public data class EqualizerBand(
    val frequencyHz: Float,
    val gainDb: Float,
)

/** The widest boost or cut of an [EqualizerBand], in dB (wider gains are clamped). */
public const val MAX_EQUALIZER_GAIN_DB: Float = 15f

/** The largest [MediaPlaybackState.loudnessGainDb], in dB. */
public const val MAX_LOUDNESS_GAIN_DB: Float = 20f
