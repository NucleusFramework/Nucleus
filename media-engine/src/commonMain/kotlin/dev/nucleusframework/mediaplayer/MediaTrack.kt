package dev.nucleusframework.mediaplayer

import androidx.compose.runtime.Immutable

/** What a [MediaTrack] carries. */
public enum class TrackType {
    /** Sound: a language, a commentary. */
    AUDIO,

    /** Picture: one of an adaptive stream's variants (its size and bitrate). */
    VIDEO,

    /** Subtitles or captions carried by the media itself. */
    TEXT,
}

/**
 * One track of the media ([MediaPlaybackState.tracks]): an audio language, a video variant, a
 * subtitle track. Select it with [MediaPlaybackState.selectTrack].
 *
 * @param id the engine's identifier, stable while the media is open.
 * @param label the name the media gives it, when it gives one.
 * @param language a BCP 47 tag, when the media gives one.
 * @param width the picture's width (video), 0 otherwise.
 * @param height the picture's height (video), 0 otherwise.
 * @param bitrate in bits per second, 0 when unknown.
 * @param selected whether it is the one playing (video: the variant on screen, whether chosen or
 *   adaptive).
 * @param codec the track's codec as the media names it (a MIME type such as `audio/ac3`, or a
 *   short name), when the engine knows it.
 * @param isSupported false for a track the platform cannot decode (an AC-3 sound on Windows): it
 *   is listed so the app can tell the user, and selecting it does nothing. A media whose every
 *   audio track is unsupported plays silent.
 */
@Immutable
@OptIn(ExperimentalVersionOverloading::class)
public data class MediaTrack(
    val id: String,
    val type: TrackType,
    val label: String? = null,
    val language: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val bitrate: Int = 0,
    val selected: Boolean = false,
    @IntroducedAt("3.1") val codec: String? = null,
    @IntroducedAt("3.1") val isSupported: Boolean = true,
)
