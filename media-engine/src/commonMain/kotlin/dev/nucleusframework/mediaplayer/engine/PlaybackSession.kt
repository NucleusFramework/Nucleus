package dev.nucleusframework.mediaplayer.engine

import dev.nucleusframework.mediaplayer.BufferedRange
import dev.nucleusframework.mediaplayer.CodecRemedy
import dev.nucleusframework.mediaplayer.EqualizerBand
import dev.nucleusframework.mediaplayer.MediaChapter
import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.MediaTrack
import dev.nucleusframework.mediaplayer.PlaybackStats
import dev.nucleusframework.mediaplayer.SeekMode
import dev.nucleusframework.mediaplayer.TimedMetadata
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.VideoFrame
import dev.nucleusframework.mediaplayer.subtitle.SubtitleCue

/**
 * The platform's side of the media player: one session per opened source.
 *
 * Every semantic of `VideoPlayerState` lives in [BackendVideoPlayerState], once for
 * all platforms (see `docs/internals/media-player.md`, "Contract"). A platform only
 * turns these commands into its engine's calls and reports what the engine did through
 * [SessionListener]: no state of its own beyond what the engine needs, no clamping, no
 * end-of-media policy, no threading guarantees to its caller beyond the ones below.
 *
 * Threading: [BackendVideoPlayerState] calls a session from its own serialized
 * context, one call at a time, never after [release]. A session may report events from
 * any thread, at any time until [release] returns; events reported later are dropped.
 */
@Suppress("TooManyFunctions") // the engine SPI: one call per capability, most with a default
internal interface PlaybackSession {
    /** Starts or resumes playback. The engine reports nothing back; [positionMs] moves. */
    fun play()

    /** Pauses playback. */
    fun pause()

    /**
     * Seeks to [positionMs] (already clamped to the duration) and shows the frame whose
     * presentation interval contains it, not the next one; answered by
     * [SessionListener.onSeekCompleted].
     */
    fun seekTo(positionMs: Long)

    /**
     * How the next seeks land. An engine without key-frame seeks keeps seeking exactly; it then
     * says so with [seeksToKeyFrames] false.
     */
    fun setSeekMode(mode: SeekMode) {}

    /** Whether [setSeekMode] with [SeekMode.CLOSEST_SYNC] lands seeks on key frames. */
    val seeksToKeyFrames: Boolean get() = false

    /** Output gain, `0..1`, already clamped. */
    fun setVolume(volume: Float)

    /** Playback rate, already clamped to the supported range. */
    fun setRate(rate: Float)

    /** Whether a rate other than 1 keeps the pitch (time-stretched) or shifts it with the speed. */
    fun setPreservesPitch(preserves: Boolean) {}

    /** Whether silent passages are skipped; engines that cannot ignore it ([skipsSilence] false). */
    fun setSkipSilence(skip: Boolean) {}

    /** Whether [setSkipSilence] skips silent passages. */
    val skipsSilence: Boolean get() = false

    /**
     * Audio processing after decoding: a gain of [loudnessGainDb] (0 = none) and peaking filters
     * for [bands] (empty = flat), both already clamped.
     */
    fun setAudioEffects(
        loudnessGainDb: Float,
        bands: List<EqualizerBand>,
    ) {}

    /** The RMS level of the audio output after the effects, in dBFS; null where the engine cannot measure it. */
    val outputLevelDb: Float? get() = null

    /**
     * Whether the engine loops on its own, gaplessly, when told to ([setLooping]); it then reports
     * each wrap with [SessionListener.onLooped] and never [SessionListener.onEnded] while looping.
     * Otherwise the player loops by seeking back to 0 at the end.
     */
    val loopsNatively: Boolean get() = false

    /** Loop at the end of the media (only called when [loopsNatively]). */
    fun setLooping(looping: Boolean) = Unit

    /**
     * Whether the engine can continue into a next source inside this session, gaplessly
     * ([queueNext]): it then reports [SessionListener.onItemTransition] instead of
     * [SessionListener.onEnded]. Otherwise the player prepares the next source in a session of its
     * own and swaps it in at the end.
     */
    val queuesNext: Boolean get() = false

    /** Plays [item] after the current source, in this session (only called when [queuesNext]). */
    fun queueNext(item: MediaItem) = Unit

    /** Forgets the source [queueNext] queued, if it has not started. */
    fun clearNext() = Unit

    /**
     * Plays the track [id] of [SessionListener.onTracks]: that audio language, that video variant
     * (no longer adaptive), those subtitles (their cues go to [SessionListener.onCues]).
     */
    fun selectTrack(id: String) = Unit

    /** Back to the engine's own choice: adaptive video, the default audio, no subtitles. */
    fun clearTrackSelection(type: TrackType) = Unit

    /** Current position in milliseconds. Cheap, callable at any rate (a cached value or an engine getter). */
    val positionMs: Long

    /**
     * The positions a live stream can seek to (its DVR window), in [positionMs]'s timeline; null
     * when the media is not live or keeps no window. Cheap, read at the position's rate.
     */
    val seekableMs: LongRange? get() = null

    /**
     * Start time of the frame on screen, rounded up to the millisecond (so the frame containing
     * it is that frame), or null when the engine cannot tell. While paused the player reports
     * this as its position: the position and the picture then name the same frame.
     */
    val displayedFrameMs: Long? get() = null

    /** Buffered spans in seconds for this item. Null means the engine cannot report ranges. */
    val bufferedRanges: List<BufferedRange>? get() = null

    /** Frames shown and dropped, and media buffered ahead, since the session opened. Cheap. */
    val stats: PlaybackStats get() = PlaybackStats()

    /**
     * The frame on screen at the video's size, or null when the engine cannot read it back. May
     * suspend (a copy on the UI thread); called from any thread, returns null once released.
     */
    suspend fun captureFrame(): VideoFrame? = null

    /**
     * What the platform's `VideoPlayerSurface` renders (a `TextureView` source on the desktop,
     * the engine's own view on mobile and the web), or null for none. Read on the serialized
     * context after [PlaybackEngine.open] returns; the session may update what it points to.
     */
    val videoOutput: Any? get() = null

    /** Frees every engine resource. Idempotent; the session reports nothing after it returns. */
    fun release()
}

/** What the media turned out to be, reported once by [SessionListener.onReady]. */
internal data class MediaInfo(
    /** Duration in milliseconds; 0 when unknown or unbounded (live streams). */
    val durationMs: Long,
    val width: Int = 0,
    val height: Int = 0,
    val hasVideo: Boolean = width > 0 && height > 0,
    val hasAudio: Boolean = true,
    val title: String? = null,
    val mimeType: String? = null,
    val bitrate: Long? = null,
    val frameRate: Float? = null,
    val audioChannels: Int? = null,
    val audioSampleRate: Int? = null,
)

/** Categories every engine maps its failures to; mirrors `VideoPlayerError`. */
internal enum class SessionErrorKind { Source, Network, Codec, Unknown }

/** Events a [PlaybackSession] reports. Any thread; order per session is preserved. */
@Suppress("TooManyFunctions") // one per engine event, the newest with a default
internal interface SessionListener {
    /** The source is open and playable; reported once, before any other event but [onError]. */
    fun onReady(info: MediaInfo)

    /** The engine stalls for data (`true`) or resumed (`false`). */
    fun onBuffering(buffering: Boolean)

    /**
     * A [PlaybackSession.seekTo] finished; [positionMs] is where it landed. An engine may answer a
     * burst of seeks with a single completion for the last one; one completion ends them all.
     */
    fun onSeekCompleted(positionMs: Long)

    /** Playback reached the end of the media (never while a native loop is on). */
    fun onEnded()

    /** The source [PlaybackSession.queueNext] queued started, described by [info]. */
    fun onItemTransition(info: MediaInfo)

    /** The media's tracks, or which of them play, changed. */
    fun onTracks(tracks: List<MediaTrack>)

    /** The text of the selected subtitle track showing now; empty between cues. */
    fun onCues(cues: List<String>)

    /**
     * The cues of the selected subtitle track showing now, with their styles, layout or picture,
     * for an engine that knows them; an engine that only has text calls [onCues].
     */
    fun onStyledCues(cues: List<SubtitleCue>)

    /** The media's chapters, once known (see `MediaPlaybackState.chapters`). */
    fun onChapters(chapters: List<MediaChapter>) {}

    /** Playback reached a timed metadata event of the stream. */
    fun onTimedMetadata(metadata: TimedMetadata) {}

    /** A native loop wrapped back to the start (see [PlaybackSession.loopsNatively]). */
    fun onLooped()

    /**
     * The engine paused on its own: audio focus lost, headphones unplugged, a phone call. Not
     * reported for a [PlaybackSession.pause] or for the end of the media.
     */
    fun onPausedByEngine()

    /** The video size changed after [onReady] (adaptive streams, rotation). */
    fun onVideoSize(
        width: Int,
        height: Int,
    )

    /** A failure, before or after [onReady]. The session is unusable afterwards. */
    fun onError(
        kind: SessionErrorKind,
        message: String,
    )

    /**
     * A [SessionErrorKind.Codec] failure that knows the [codec] the platform has no decoder for,
     * and what the user can install for it ([remedies], best first).
     */
    fun onCodecError(
        message: String,
        codec: String?,
        remedies: List<CodecRemedy>,
    ) = onError(SessionErrorKind.Codec, message)
}

/** Opens sessions; one per platform. See [dev.nucleusframework.mediaplayer.VideoPlayerState]. */
internal interface PlaybackEngine {
    /**
     * Starts opening [item] with its request headers and format hint, and returns its session at once.
     * The outcome arrives on [listener]: [SessionListener.onReady] or [SessionListener.onError].
     * Must not throw: a source that cannot even be attempted is reported through [listener].
     */
    fun open(
        item: MediaItem,
        listener: SessionListener,
    ): PlaybackSession

    /** The URI [VideoPlayerState.openAsset] opens for a bundled [fileName], or null when unsupported. */
    fun assetUri(fileName: String): String? = null

    /** Empties the platform's media cache, where it has one. */
    fun clearCache() = Unit
}
