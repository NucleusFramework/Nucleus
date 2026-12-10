package dev.nucleusframework.mediaplayer.web

import dev.nucleusframework.mediaplayer.AdaptiveFormat
import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi
import dev.nucleusframework.mediaplayer.MediaChapter
import dev.nucleusframework.mediaplayer.MediaTrack
import dev.nucleusframework.mediaplayer.TimedMetadata
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.VideoPlayerError
import dev.nucleusframework.mediaplayer.subtitle.StyledCueCodec
import dev.nucleusframework.mediaplayer.subtitle.SubtitleCue
import org.w3c.dom.HTMLVideoElement

/**
 * A streaming format the browser does not play the same way everywhere (HLS, DASH), played in the
 * session's `<video>` through MSE by a player shipped in its own module (`media-hls`, …), as
 * Media3 ships `media3-exoplayer-hls`. The module registers it in [WebStreaming] when loaded.
 */
@InternalMediaPlayerApi
public interface WebStreamingPlayer {
    /** The explicit streaming format this module handles, or null for URI-based selection only. */
    public val format: AdaptiveFormat? get() = null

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

    /**
     * The player cannot run the media's video codec ([codec], e.g. `"MPEG-2"`): play natively,
     * and fail with a codec error naming it if the element shows no picture either.
     */
    public fun onVideoCodecUnsupported(codec: String) {
        onUnsupported()
    }

    /** The stream failed for good (the player gave up retrying). */
    public fun onError(error: VideoPlayerError)

    /** The stream's tracks, or which of them play, changed. */
    public fun onTracks(tracks: List<MediaTrack>) {}

    /** The text of the selected subtitle track showing now. */
    public fun onCues(cues: List<String>) {}

    /** The cues of the selected subtitle track showing now, styled and positioned. */
    public fun onStyledCues(cues: List<SubtitleCue>) {
        onCues(cues.map { it.text })
    }

    /** Playback reached a timed metadata event of the stream. */
    public fun onTimedMetadata(metadata: TimedMetadata) {}

    /** The stream's chapters, once read. */
    public fun onChapters(chapters: List<MediaChapter>) {}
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

    /** Bytes the stream downloaded so far (playlists, segments, ranges); 0 when the player does not count. */
    public val bytesReceived: Long get() = 0

    /** The player's estimate of the download speed, in bits per second; 0 when it has none. */
    public val downloadBitsPerSecond: Long get() = 0
}

/**
 * Tracks as a streaming player's JavaScript writes them: one per line, fields split by a tab:
 * `<v|a|t>:<index>`, label, language, width, height, bitrate, selected (`1`).
 */
@InternalMediaPlayerApi
public fun decodeStreamTracks(encoded: String): List<MediaTrack> =
    encoded.lines().filter { it.isNotBlank() }.mapNotNull { line ->
        val f = line.split('\t')
        if (f.size < TRACK_FIELDS) return@mapNotNull null
        MediaTrack(
            id = f[0],
            type =
                when (f[0].substringBefore(':')) {
                    "v" -> TrackType.VIDEO
                    "a" -> TrackType.AUDIO
                    else -> TrackType.TEXT
                },
            label = f[1].ifEmpty { null },
            language = f[2].ifEmpty { null },
            width = f[3].toIntOrNull() ?: 0,
            height = f[4].toIntOrNull() ?: 0,
            bitrate = f[5].toIntOrNull() ?: 0,
            selected = f[6] == "1",
        )
    }

/** Cue texts as a streaming player's JavaScript writes them, split by U+0001 ([StyledCueCodec] reads styles too). */
@InternalMediaPlayerApi
public fun decodeStreamCues(encoded: String): List<String> =
    if (encoded.isEmpty()) emptyList() else encoded.split('\u0001')

private const val TRACK_FIELDS = 7

/** The streaming players the modules on the classpath registered. */
@InternalMediaPlayerApi
public object WebStreaming {
    private val players = mutableListOf<WebStreamingPlayer>()

    /** Called once by a streaming module when it loads. */
    public fun register(player: WebStreamingPlayer) {
        if (player !in players) players += player
    }

    internal fun playerFor(
        uri: String,
        format: AdaptiveFormat?,
    ): WebStreamingPlayer? {
        // Containers no module handles (Matroska, FLV, …) go through the built-in remuxer.
        if (format ==
            null
        ) {
            return players.firstOrNull { it.handles(uri) } ?: DemuxedMsePlayer.takeIf { it.handles(uri) }
        }
        return players.firstOrNull { it.format == format }
    }
}

/**
 * Where [dev.nucleusframework.mediaplayer.MediaDownloads] keeps stored media on the web: Cache
 * Storage [CACHE], each name keyed under [ORIGIN] (`<ORIGIN>/<id>/<name>`). A streaming module
 * answers a request under [ORIGIN] from that cache (a stored DASH or Smooth Streaming stream plays
 * from its manifest's key), the query of the request folded into the key as `%3F<query>`, `/`
 * and `?` in it encoded.
 */
@InternalMediaPlayerApi
public object WebOffline {
    /** The origin of every stored name's key; never fetched from the network. */
    public const val ORIGIN: String = "https://nucleus-offline.invalid"

    /** The Cache Storage cache holding the stored files. */
    public const val CACHE: String = "nucleus-media-downloads"
}
