package dev.nucleusframework.mediaplayer.web

import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi
import dev.nucleusframework.mediaplayer.MediaTrack
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.VideoPlayerError
import org.w3c.dom.HTMLVideoElement

/**
 * A streaming format the browser does not play the same way everywhere (HLS, DASH), played in the
 * session's `<video>` through MSE by a player shipped in its own module (`media-hls`, …), as
 * Media3 ships `media3-exoplayer-hls`. The module registers it in [WebStreaming] when loaded.
 */
@InternalMediaPlayerApi
public interface WebStreamingPlayer {
    /** Whether [uri] is this format (an `.m3u8`, an `.mpd`, …). */
    public fun handles(uri: String): Boolean

    /**
     * Starts playing [uri] in [video], sending [headers] with every request (playlists,
     * segments), and returns at once; what happens next goes to [events].
     * When the browser cannot run it (no MSE), [WebStreamEvents.onUnsupported]: the engine then
     * gives [uri] to the element itself.
     */
    public fun attach(
        video: HTMLVideoElement,
        uri: String,
        headers: Map<String, String>,
        events: WebStreamEvents,
    ): WebStream
}

/** What a [WebStreamingPlayer] reports about one stream. */
@InternalMediaPlayerApi
public interface WebStreamEvents {
    /** The browser cannot run the player: play natively. */
    public fun onUnsupported()

    /** The stream failed for good (the player gave up retrying). */
    public fun onError(error: VideoPlayerError)

    /** The stream's tracks, or which of them play, changed. */
    public fun onTracks(tracks: List<MediaTrack>) {}

    /** The text of the selected subtitle track showing now. */
    public fun onCues(cues: List<String>) {}
}

/** One stream a [WebStreamingPlayer] plays; released with its session. */
@InternalMediaPlayerApi
public interface WebStream {
    /** Stops loading and detaches from the element. Idempotent. */
    public fun release()

    /** Plays the track [id] of [WebStreamEvents.onTracks]. */
    public fun selectTrack(id: String) {}

    /** Back to the player's choice for [type]: adaptive video, the default audio, no subtitles. */
    public fun clearTrackSelection(type: TrackType) {}
}

/** The streaming players the modules on the classpath registered. */
@InternalMediaPlayerApi
public object WebStreaming {
    private val players = mutableListOf<WebStreamingPlayer>()

    /** Called once by a streaming module when it loads. */
    public fun register(player: WebStreamingPlayer) {
        if (player !in players) players += player
    }

    internal fun playerFor(uri: String): WebStreamingPlayer? = players.firstOrNull { it.handles(uri) }
}
