package dev.nucleusframework.mediaplayer.audio

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import dev.nucleusframework.mediaplayer.AudioMode
import dev.nucleusframework.mediaplayer.CacheConfig
import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi
import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.MediaPlaybackState
import dev.nucleusframework.mediaplayer.MediaTrack
import dev.nucleusframework.mediaplayer.RepeatMode
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.VideoPlayerError
import dev.nucleusframework.mediaplayer.createMediaPlaybackState

/** What an [AudioPlayer] is doing. */
public enum class AudioPlayerState {
    /** Playing. */
    PLAYING,

    /** Media is loaded and stands still: paused, stopped, or at its end. */
    PAUSED,

    /** Opening the media, or waiting for data. */
    BUFFERING,

    /** No media: never opened, failed, or released. */
    IDLE,
}

/** Receives an [AudioPlayer]'s failures. */
public fun interface ErrorListener {
    /** Playback failed; [message] says why. */
    public fun onError(message: String?)
}

/**
 * Plays audio with the platform's own decoders: Media Foundation on Windows, AVFoundation on
 * macOS and iOS, Media3 on Android, the browser on the web. Built on the same [MediaPlaybackState]
 * as the video player, so it opens the same sources and behaves the same way to the millisecond
 * (see `docs/internals/media-player.md`, "Contract"). MP3, AAC (M4A), WAV and FLAC play everywhere.
 *
 * Every call is safe from any thread. The state reads ([state], [positionMs], [durationMs], …)
 * are Compose snapshot state.
 *
 * ```kotlin
 * val player = AudioPlayer()
 * player.play("https://example.com/track.mp3")
 * // …
 * player.release()
 * ```
 */
@Stable
public class AudioPlayer(
    audioMode: AudioMode = AudioMode(),
    cacheConfig: CacheConfig = CacheConfig(),
) {
    /** The playback this player drives. For Nucleus's conformance runners. */
    @InternalMediaPlayerApi
    public val playback: MediaPlaybackState = createMediaPlaybackState(audioMode, cacheConfig, audioOnly = true)

    /** What the player is doing now. */
    public val state: AudioPlayerState
        get() =
            when {
                playback.isLoading -> AudioPlayerState.BUFFERING
                playback.isPlaying -> AudioPlayerState.PLAYING
                playback.hasMedia -> AudioPlayerState.PAUSED
                else -> AudioPlayerState.IDLE
            }

    /** Whether the media is playing (or about to, once its data arrives). */
    public val isPlaying: Boolean get() = playback.isPlaying

    /** Position in milliseconds; 0 without media. */
    public val positionMs: Long get() = playback.positionMs

    /** Duration in milliseconds; 0 without media, or when unknown (live streams). */
    public val durationMs: Long get() = playback.durationMs

    /** The last failure, until the next [play] of a URL. */
    public val error: VideoPlayerError? get() = playback.error

    /** Output gain, `0..1` ([setVolume]). */
    public val volume: Float get() = playback.volume

    /** Playback rate, `0.25..2` ([setRate]). */
    public val rate: Float get() = playback.playbackSpeed

    /** Whether the media restarts from the beginning at its end. */
    public var loop: Boolean
        get() = playback.loop
        set(value) {
            playback.loop = value
        }

    /**
     * Opens [url] and plays it from the start: an `http(s)` URL, a file path, a `file:` URI, or a
     * Compose resource URI (`Res.getUri("files/track.mp3")`).
     *
     * @param loop restart from the beginning at the end, until [stop] or the next [play] of a URL.
     */
    public fun play(
        url: String,
        loop: Boolean = false,
    ) {
        // Open first: the state is then "loading" when the loop change is applied, so no stale
        // state of the previous source is published in between.
        playback.openUri(url, InitialPlayerState.PLAY)
        playback.loop = loop
    }

    /** The items [play] (playlist form) gave; one item after [play] with a URL. */
    public val playlist: List<MediaItem> get() = playback.playlist

    /** Index in [playlist] of the item playing, or -1. */
    public val currentIndex: Int get() = playback.currentIndex

    /** What happens at the end of an item. */
    public var repeatMode: RepeatMode
        get() = playback.repeatMode
        set(value) {
            playback.repeatMode = value
        }

    /** Plays the playlist in a random order, each item once per pass. */
    public var shuffle: Boolean
        get() = playback.shuffle
        set(value) {
            playback.shuffle = value
        }

    /** Called with [currentIndex] when another item starts, on the main thread when there is one. */
    public var onItemChanged: ((Int) -> Unit)?
        get() = playback.onItemChanged
        set(value) {
            playback.onItemChanged = value
        }

    /**
     * Plays [items] from [startIndex], each after the previous one, prepared ahead for a
     * near-gapless switch.
     */
    public fun play(
        items: List<MediaItem>,
        startIndex: Int = 0,
    ): Unit = playback.setPlaylist(items, startIndex, InitialPlayerState.PLAY)

    /** Whether the media is a live stream (a radio): no duration, [seekTo] within its window only. */
    public val isLive: Boolean get() = playback.isLive

    /** The media's tracks; an audio player selects among the [TrackType.AUDIO] ones. */
    public val tracks: List<MediaTrack> get() = playback.tracks

    /** Plays [track] (an audio language of the media). */
    public fun selectTrack(track: MediaTrack): Unit = playback.selectTrack(track)

    /** Goes to the next item. */
    public fun next(): Unit = playback.next()

    /** Goes back to the previous item in its first seconds, to the start of the current one after. */
    public fun previous(): Unit = playback.previous()

    /** Opens the item at [index] of the playlist. */
    public fun skipTo(index: Int): Unit = playback.skipTo(index)

    /** Resumes playback (from the start once the end was reached). */
    public fun play(): Unit = playback.play()

    /** Pauses, keeping the position. */
    public fun pause(): Unit = playback.pause()

    /** Pauses and goes back to the start. */
    public fun stop(): Unit = playback.stop()

    /** Seeks to [time] milliseconds, clamped to the duration. */
    public fun seekTo(time: Long): Unit = playback.seekToMillis(time)

    /** Sets the output gain, clamped to `0..1`; it does not change the system volume. */
    public fun setVolume(volume: Float) {
        playback.volume = volume
    }

    /** Sets the playback rate, clamped to `0.25..2`. */
    public fun setRate(rate: Float) {
        playback.playbackSpeed = rate
    }

    /** Position in milliseconds, or null without media. */
    public fun currentPosition(): Long? = positionMs.takeIf { playback.hasMedia }

    /** Duration in milliseconds, or null without media or when unknown. */
    public fun currentDuration(): Long? = durationMs.takeIf { playback.hasMedia && it > 0 }

    /** The current [state]. */
    public fun currentPlayerState(): AudioPlayerState = state

    /** The current [volume]. */
    public fun currentVolume(): Float = volume

    /** Receives every failure from now on (on the main thread when there is one); null stops. */
    public fun setOnErrorListener(listener: ErrorListener?) {
        playback.onError = listener?.let { l -> { e: VideoPlayerError -> l.onError(e.message) } }
    }

    /** Releases the player's engine; the player must not be used afterwards. */
    public fun release(): Unit = playback.dispose()
}

private val VideoPlayerError.message: String
    get() =
        when (this) {
            is VideoPlayerError.CodecError -> message
            is VideoPlayerError.NetworkError -> message
            is VideoPlayerError.SourceError -> message
            is VideoPlayerError.UnknownError -> message
        }

/** A snapshot of an [AudioPlayer], for display. */
@Immutable
public data class ComposeAudioPlayerLiveState(
    val player: AudioPlayer,
    val state: AudioPlayerState,
    val volume: Float,
    val position: Long,
    val duration: Long,
)

/**
 * Creates and remembers an [AudioPlayer], released when the composable leaves the composition,
 * and reads its state: the caller recomposes as the player plays.
 */
@Composable
public fun rememberAudioPlayerLiveState(
    audioMode: AudioMode = AudioMode(),
    cacheConfig: CacheConfig = CacheConfig(),
): ComposeAudioPlayerLiveState {
    val player = remember(audioMode, cacheConfig) { AudioPlayer(audioMode, cacheConfig) }
    DisposableEffect(player) { onDispose { player.release() } }
    return ComposeAudioPlayerLiveState(
        player = player,
        state = player.state,
        volume = player.volume,
        position = player.positionMs,
        duration = player.durationMs,
    )
}
