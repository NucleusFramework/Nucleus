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
 */
@Immutable
public data class MediaItem(
    val uri: String,
    val title: String? = null,
    val artist: String? = null,
    val artworkUri: String? = null,
    val headers: Map<String, String> = emptyMap(),
)

/** What happens at the end of an item. */
public enum class RepeatMode {
    /** The next item plays; the playlist stops after the last one. */
    OFF,

    /** The current item starts over, forever ([MediaPlaybackState.loop]). */
    ONE,

    /** The next item plays; the first one follows the last one. */
    ALL,
}
