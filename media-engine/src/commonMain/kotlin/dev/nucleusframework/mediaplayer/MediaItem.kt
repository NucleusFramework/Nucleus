package dev.nucleusframework.mediaplayer

import androidx.compose.runtime.Immutable

/**
 * One entry of a playlist ([MediaPlaybackState.setPlaylist]): what to open, and what the system's
 * media controls show while it plays.
 *
 * @param uri a URL, a file path or a `file:` URI, as [MediaPlaybackState.openUri] takes.
 * @param title shown by the system's media controls; the media's own title when null.
 * @param artist shown by the system's media controls.
 * @param artworkUri an image shown by the system's media controls.
 * @param headers HTTP request headers sent with every request for [uri] (and, for HLS / DASH,
 *   its playlists and segments): `Authorization`, `Cookie`, `User-Agent`, … See
 *   `docs/internals/media-player.md` for what each platform can send.
 * @param mimeType optional manifest type for a URL without a useful extension, such as
 *   `application/vnd.apple.mpegurl` (HLS) or `application/dash+xml` (DASH). A recognized hint
 *   takes precedence over the extension. AVFoundation plays HLS and accepts explicit hints on
 *   iOS 17+ and macOS 14+. DASH requires a DASH-capable engine.
 */
@Immutable
@OptIn(ExperimentalVersionOverloading::class)
public data class MediaItem(
    val uri: String,
    val title: String? = null,
    val artist: String? = null,
    val artworkUri: String? = null,
    val headers: Map<String, String> = emptyMap(),
    @IntroducedAt("3.1") val mimeType: String? = null,
)

internal enum class AdaptiveFormat(
    val mimeType: String,
) {
    HLS("application/vnd.apple.mpegurl"),
    DASH("application/dash+xml"),
    ;

    companion object {
        fun fromMimeType(value: String?): AdaptiveFormat? =
            when (value?.substringBefore(';')?.trim()?.lowercase()) {
                HLS.mimeType, "application/x-mpegurl", "application/mpegurl", "audio/mpegurl", "audio/x-mpegurl" -> HLS
                DASH.mimeType -> DASH
                else -> null
            }
    }
}

/** What happens at the end of an item. */
public enum class RepeatMode {
    /** The next item plays; the playlist stops after the last one. */
    OFF,

    /** The current item starts over, forever ([MediaPlaybackState.loop]). */
    ONE,

    /** The next item plays; the first one follows the last one. */
    ALL,
}
