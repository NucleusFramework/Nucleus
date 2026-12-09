package dev.nucleusframework.mediaplayer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import dev.nucleusframework.mediaplayer.subtitle.SubtitleCue
import dev.nucleusframework.mediaplayer.util.PipResult
import io.github.vinceglb.filekit.PlatformFile

private const val SLIDER_UNITS_PER_PERCENT = 10f

/**
 * Represents the state and controls for a video player. This class provides properties
 * and methods to manage video playback, including play, pause, stop, seeking, and more.
 * It maintains information about the playback state, such as whether the video is
 * currently playing, volume levels, and playback position.
 *
 * Functions of this class are tied to managing and interacting with the underlying
 * video player implementation.
 *
 * @constructor Initializes an instance of the video player state.
 */
@Stable
public interface VideoPlayerState {
    /**
     * The playback this player shows: every behaviour of the player, and the settings its own API
     * does not mirror (loudness, equalizer, pitch, silences, timed metadata). What
     * `MediaSessionEffect` and the other playback-level APIs take.
     */
    public val playback: MediaPlaybackState

    // Properties related to media state
    public val hasMedia: Boolean

    /**
     * Indicates whether the video is currently playing.
     */
    public val isPlaying: Boolean
    public val isLoading: Boolean

    /**
     * Controls the playback volume. Valid values are within the range of 0.0 (muted) to 1.0 (maximum volume).
     */
    public var volume: Float

    /**
     * Represents the current playback position as a value between 0.0 and 1000.0.
     */
    public var sliderPos: Float

    /**
     * Denotes whether the user is manually adjusting the playback position.
     */
    public var userDragging: Boolean

    /**
     * Specifies if the video should loop when it reaches the end.
     */
    public var loop: Boolean
    public var playbackSpeed: Float

    /** Whether the current source can report [bufferedRanges], even when its buffer is empty. */
    public val isBufferedRangeSupported: Boolean get() = false

    /**
     * Buffered time spans in seconds, sorted and merged where they touch. Android reports the span
     * from the playhead to its buffered position. Other engines can report gaps after a seek.
     * On Linux, [isBufferedRangeSupported] is false for streams that only report a buffer-fill level.
     */
    public val bufferedRanges: List<BufferedRange> get() = emptyList()

    /**
     * End of the span at [currentTime], as a percentage of [duration]. A gap ends the indicator at
     * the playhead. The result is zero without a known duration or range support.
     */
    public val bufferedPercentage: Float
        get() = if (isBufferedRangeSupported) bufferedRanges.bufferedPercentageAt(currentTime, duration) else 0f

    /** [bufferedPercentage] on the same 0–1000 scale as [sliderPos]. */
    public val bufferedSliderPos: Float get() = bufferedPercentage * SLIDER_UNITS_PER_PERCENT

    /** Frames shown and dropped, and media buffered ahead, since the media opened (a snapshot: poll it). */
    public val stats: PlaybackStats get() = PlaybackStats()

    /**
     * How seeks land: [SeekMode.EXACT] (the frame containing the target, the default) or
     * [SeekMode.CLOSEST_SYNC] (the closest key frame, faster: for scrubbing).
     */
    @Suppress("UNUSED_PARAMETER") // the default: an implementation without seek modes seeks exactly
    public var seekMode: SeekMode
        get() = SeekMode.EXACT
        set(value) {}

    /**
     * Callback invoked when playback reaches the end of the media.
     * Only called when [loop] is false. May be invoked from a background thread.
     */
    public var onPlaybackEnded: (() -> Unit)?

    /**
     * Callback invoked when playback restarts from the beginning due to looping.
     * Only called when [loop] is true. May be invoked from a background thread.
     */
    public var onRestart: (() -> Unit)?

    /** Playback speed bounds. */
    public companion object {
        /** Slowest supported [playbackSpeed]. */
        public const val MIN_PLAYBACK_SPEED: Float = 0.25f

        /** Fastest supported [playbackSpeed]. */
        public const val MAX_PLAYBACK_SPEED: Float = 2.0f
    }

    /**
     * Returns the current playback position as a formatted string.
     */
    public val positionText: String

    /**
     * Returns the total duration of the video as a formatted string.
     */
    public val durationText: String
    public val currentTime: Double

    /**
     * Returns the total duration of the media in seconds.
     */
    public val duration: Double
    public var isFullscreen: Boolean
    public val aspectRatio: Float

    public val isPipSupported: Boolean get() = false
    public var isPipActive: Boolean get() = false
        set(value) {}
    public var isPipEnabled: Boolean get() = false
        set(value) {}

    /** Enters picture-in-picture, where the platform supports it. */
    public suspend fun enterPip(): PipResult = PipResult.NotSupported

    // Functions to control playback

    /**
     * Starts or resumes video playback.
     */
    public fun play()

    /**
     * Pauses video playback.
     */
    public fun pause()

    /**
     * Stops playback and resets the player state.
     */
    public fun stop()

    /**
     * Seeks to a specific playback position. The [value] should be between 0.0 and 1000.0.
     */
    public fun seekTo(value: Float)

    /**
     * Begins a user-driven seek interaction (e.g. slider drag).
     * Updates the visual slider position without performing the actual seek on the player.
     * Must be followed by [seekFinished] to commit the seek.
     */
    public fun seekStart(value: Float) {
        userDragging = true
        sliderPos = value
    }

    /**
     * Commits the seek after a user-driven seek interaction.
     * Performs the actual seek on the player and ends the dragging state.
     */
    public fun seekFinished() {
        seekTo(sliderPos)
        userDragging = false
    }

    /**
     * Restarts playback from the beginning. Works reliably from any state,
     * including when playback has ended.
     */
    public fun restart() {
        seekTo(0f)
        play()
    }

    /** Enters or leaves fullscreen playback. */
    public fun toggleFullscreen()

    // Playlist

    /** The items [setPlaylist] gave; one item after [openUri]. */
    public val playlist: List<MediaItem> get() = emptyList()

    /** Index in [playlist] of the item playing, or -1. */
    public val currentIndex: Int get() = -1

    /** What happens at the end of an item; [RepeatMode.ONE] is [loop]. */
    public var repeatMode: RepeatMode
        get() = if (loop) RepeatMode.ONE else RepeatMode.OFF
        set(value) {
            loop = value == RepeatMode.ONE
        }

    /** Plays the playlist in a random order, each item once per pass. */
    public var shuffle: Boolean
        get() = false
        set(value) {}

    /** Called with [currentIndex] when another item of the playlist starts. */
    public var onItemChanged: ((Int) -> Unit)?
        get() = null
        set(value) {}

    /**
     * Replaces the playlist with [items] and opens the one at [startIndex]; each item then
     * follows the previous one at its end, prepared ahead for a near-gapless switch.
     */
    public fun setPlaylist(
        items: List<MediaItem>,
        startIndex: Int = 0,
        initializeplayerState: InitialPlayerState = InitialPlayerState.PLAY,
    ) {
        items.getOrNull(startIndex)?.let { openUri(it.uri, initializeplayerState) }
    }

    /** Goes to the next item ([shuffle] and [repeatMode] apply). */
    public fun next() {}

    /** Goes back to the previous item in its first seconds, to the start of the current one after. */
    public fun previous() {}

    /** Opens the item at [index] of the playlist. */
    public fun skipTo(index: Int) {}

    // Live

    /** Whether the media is a live stream (no end; [duration] 0). */
    public val isLive: Boolean get() = false

    /** Start of a live stream's seekable window (DVR), in ms; [seekTo] spans the window. */
    public val seekableStartMs: Long get() = 0L

    /** End of a live stream's seekable window (the live edge), in ms. */
    public val seekableEndMs: Long get() = 0L

    // Tracks

    /** The media's tracks: audio languages, video variants, subtitles carried by the media. */
    public val tracks: List<MediaTrack> get() = emptyList()

    /** The text of the selected subtitle track showing now, drawn by [VideoPlayerSurface]. */
    public val cues: List<String> get() = emptyList()

    /**
     * The cues of the selected subtitle track showing now, with the styles and positions the
     * engine reports ([cues] as unstyled cues when it reports none); drawn by [VideoPlayerSurface].
     */
    public val subtitleCues: List<SubtitleCue> get() = cues.map { SubtitleCue(0, 0, it) }

    /** Plays [track]: that audio language, that video variant, those subtitles. */
    public fun selectTrack(track: MediaTrack) {}

    /** Back to the engine's choice for [type]: adaptive video, the default audio, no subtitles. */
    public fun clearTrackSelection(type: TrackType) {}

    // Functions to manage media sources

    /**
     * Opens a video file or URL for playback.
     */
    public fun openUri(
        uri: String,
        initializeplayerState: InitialPlayerState = InitialPlayerState.PLAY,
    )

    /**
     * Opens [uri], sending [headers] with every HTTP request for it (playlists and segments
     * included): `Authorization`, `Cookie`, `User-Agent`, … See [MediaItem.headers].
     */
    public fun openUri(
        uri: String,
        headers: Map<String, String>,
        initializeplayerState: InitialPlayerState = InitialPlayerState.PLAY,
    ) {
        setPlaylist(listOf(MediaItem(uri, headers = headers)), 0, initializeplayerState)
    }

    /**
     * Opens [uri] as [format] with optional HTTP [headers], for example
     * `openUri(signedUrl, format = AdaptiveFormat.HLS)`. See [MediaItem.format].
     */
    public fun openUri(
        uri: String,
        format: AdaptiveFormat,
        headers: Map<String, String> = emptyMap(),
        initializeplayerState: InitialPlayerState = InitialPlayerState.PLAY,
    ) {
        setPlaylist(listOf(MediaItem(uri, headers = headers, format = format)), 0, initializeplayerState)
    }

    /** Opens a local file picked with FileKit for playback. */
    public fun openFile(
        file: PlatformFile,
        initializeplayerState: InitialPlayerState = InitialPlayerState.PLAY,
    )

    /**
     * Opens a media file bundled with the application.
     *
     * On Android, plays directly from the APK's `assets/` directory via the `asset:///` URI scheme (zero-copy).
     * On iOS, resolves the file from the app bundle via `NSBundle.mainBundle`.
     *
     * @param fileName the file name or relative path (e.g. `"video.mp4"` or `"videos/intro.mp4"`)
     * @throws UnsupportedOperationException on platforms where asset loading is not yet supported
     */
    public fun openAsset(
        fileName: String,
        initializeplayerState: InitialPlayerState = InitialPlayerState.PLAY,
    ): Unit = throw UnsupportedOperationException("openAsset is not supported on this platform")

    // Error handling
    public val error: VideoPlayerError?

    /** Clears [error]. */
    public fun clearError()

    // Metadata
    public val metadata: VideoMetadata

    // Subtitle management
    public var subtitlesEnabled: Boolean
    public var currentSubtitleTrack: SubtitleTrack?
    public val availableSubtitleTracks: MutableList<SubtitleTrack>
    public var subtitleTextStyle: TextStyle
    public var subtitleBackgroundColor: Color

    /** Shows [track], or hides the subtitles when it is `null`. */
    public fun selectSubtitleTrack(track: SubtitleTrack?)

    /** Hides the subtitles. */
    public fun disableSubtitles()

    // Cache management

    /**
     * Clears the shared video cache, removing all cached media data from disk.
     *
     * This is a no-op on platforms that do not support caching or when caching
     * is not enabled.
     */
    public fun clearCache() {}

    // Cleanup

    /**
     * Releases all resources used by the video player (native players, coroutines, observers, etc.).
     *
     * **You do not need to call this manually** when using [rememberVideoPlayerState], which is the
     * recommended way to create a player state in a composable. It automatically calls [dispose]
     * via a [DisposableEffect] when the composable leaves the composition.
     *
     * Only call this directly if you create the state manually via [createVideoPlayerState] outside
     * of a composable lifecycle:
     * ```
     * val state = createVideoPlayerState()
     * try {
     *     // use the player...
     * } finally {
     *     state.dispose()
     * }
     * ```
     *
     * After calling [dispose], the state should not be reused.
     */
    public fun dispose()
}

/**
 *  Create platform-specific video player state. Supported platforms include Windows,
 *  macOS, and Linux.
 *
 * @param audioMode The audio mode configuration for the player.
 * @param cacheConfig Optional caching configuration. When [CacheConfig.enabled] is `true`,
 *   video data fetched via [VideoPlayerState.openUri] is cached on disk so that subsequent
 *   plays of the same URI avoid a full re-download. Currently only effective on Android and iOS.
 */
public expect fun createVideoPlayerState(
    audioMode: AudioMode = AudioMode(),
    cacheConfig: CacheConfig = CacheConfig(),
): VideoPlayerState

/**
 * Creates and remembers a [VideoPlayerState], automatically releasing all player resources
 * when the composable leaves the composition.
 *
 * This is the **recommended** way to obtain a [VideoPlayerState]. You do not need to call
 * [VideoPlayerState.dispose] yourself — cleanup is handled via [DisposableEffect].
 *
 * ```
 * @Composable
 * fun MyPlayer() {
 *     val playerState = rememberVideoPlayerState()
 *     // use playerState — resources are freed automatically on removal
 * }
 * ```
 *
 * @param audioMode The audio mode configuration for the player.
 * @param cacheConfig Optional caching configuration. When [CacheConfig.enabled] is `true`,
 *   video data fetched via [VideoPlayerState.openUri] is cached on disk so that subsequent
 *   plays of the same URI avoid a full re-download. Currently only effective on Android and iOS.
 * @return The remembered instance of [VideoPlayerState].
 */
@Composable
public fun rememberVideoPlayerState(
    audioMode: AudioMode = AudioMode(),
    cacheConfig: CacheConfig = CacheConfig(),
): VideoPlayerState {
    val playerState = remember(audioMode, cacheConfig) { createVideoPlayerState(audioMode, cacheConfig) }
    DisposableEffect(Unit) {
        onDispose {
            playerState.dispose()
        }
    }
    return playerState
}

/**
 * Helper to mock the [VideoPlayerState].
 */
public data class PreviewableVideoPlayerState(
    override val hasMedia: Boolean = true,
    override val isPlaying: Boolean = true,
    override val isLoading: Boolean = false,
    override var volume: Float = 1f,
    override var sliderPos: Float = 500f,
    override var userDragging: Boolean = false,
    override var loop: Boolean = true,
    override var playbackSpeed: Float = 1f,
    override val positionText: String = "00:05",
    override val durationText: String = "00:10",
    override val currentTime: Double = 5000.0,
    override val duration: Double = 10.0,
    override var isFullscreen: Boolean = false,
    override val aspectRatio: Float = 1.7f,
    override val error: VideoPlayerError? = null,
    override val metadata: VideoMetadata = VideoMetadata(),
    override var subtitlesEnabled: Boolean = false,
    override var currentSubtitleTrack: SubtitleTrack? = null,
    override val availableSubtitleTracks: MutableList<SubtitleTrack> = emptyList<SubtitleTrack>().toMutableList(),
    override var subtitleTextStyle: TextStyle = TextStyle.Default,
    override var subtitleBackgroundColor: Color = Color.Transparent,
    override val isPipSupported: Boolean = false,
    override var isPipActive: Boolean = false,
    override var isPipEnabled: Boolean = false,
    override var onPlaybackEnded: (() -> Unit)? = null,
    override var onRestart: (() -> Unit)? = null,
) : VideoPlayerState {
    override var isBufferedRangeSupported: Boolean = false
    override var bufferedRanges: List<BufferedRange> = emptyList()

    // A real playback, made only if something asks for it: previews never do.
    override val playback: MediaPlaybackState by lazy { createMediaPlaybackState() }

    override fun play() {}

    override fun pause() {}

    override fun stop() {}

    override fun seekTo(value: Float) {}

    override fun toggleFullscreen() {}

    override fun openUri(
        uri: String,
        initializeplayerState: InitialPlayerState,
    ) {}

    override fun openFile(
        file: PlatformFile,
        initializeplayerState: InitialPlayerState,
    ) {}

    override fun clearError() {}

    override fun selectSubtitleTrack(track: SubtitleTrack?) {}

    override fun disableSubtitles() {}

    override fun dispose() {}
}
