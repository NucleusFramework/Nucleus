package dev.nucleusframework.mediaplayer

import androidx.compose.runtime.Stable

/**
 * An external subtitle track: SRT, WebVTT, ASS / SSA, TTML, PGS (`.sup`) or CEA-608 captions in
 * Scenarist SCC, recognised from the file content, then its extension.
 *
 * @property label name shown to the user.
 * @property language BCP 47 language code.
 * @property src URL or file path of the subtitle file.
 */
@Stable
public data class SubtitleTrack(
    val label: String,
    val language: String,
    val src: String,
)
