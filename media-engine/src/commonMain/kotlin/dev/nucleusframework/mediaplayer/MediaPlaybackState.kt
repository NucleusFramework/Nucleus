package dev.nucleusframework.mediaplayer

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.nucleusframework.mediaplayer.engine.MediaInfo
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener
import dev.nucleusframework.mediaplayer.subtitle.SubtitleCue
import dev.nucleusframework.mediaplayer.util.TaggedLogger
import dev.nucleusframework.mediaplayer.util.formatTime
import dev.nucleusframework.mediaplayer.util.getUri
import io.github.vinceglb.filekit.PlatformFile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.roundToLong

private val logger = TaggedLogger("VideoPlayer")

/** How often the position is read from the engine while media is loaded. */
internal const val POSITION_TICK_MS: Long = 100L

private const val BUFFER_POLL_MS = 500L
private const val SLIDER_MAX = 1000f
private const val MILLIS = 1000.0
private const val NO_SEEK = -1L

/** 3 s of ticks: how long an unanswered seek may hold the position back. */
private const val SEEK_HOLD_TICKS = 30

/** Reads after a pause before the position freezes: 200 ms. */
private const val PAUSE_SETTLE_TICKS = 2
private const val UNSET = -1f

/**
 * Playback of one media source at a time, with no UI: the transport, position, errors and
 * metadata shared by the video player (`media-player`) and the audio player (`audio-player`).
 * All of its behaviour is defined here, once, and the platform only supplies a [PlaybackEngine]:
 * that is what keeps the players identical (see `docs/internals/media-player.md`, "Contract",
 * which every rule below implements). Create it with [createMediaPlaybackState].
 *
 * Public calls are safe from any thread. Each one updates the state you read right away
 * (so [isPlaying] is `true` as soon as [play] returns) and queues its engine command on a
 * serialized context, where the engine's events are handled too, in the order they
 * happened. [onPlaybackEnded] and [onRestart] run on the main thread when there is one.
 */
@OptIn(InternalMediaPlayerApi::class)
@Stable
// The one state machine every rule of the contract lives in: splitting it would scatter the rules
// that must see each other's state on the same serialized context.
@Suppress("LargeClass", "TooManyFunctions")
public class MediaPlaybackState internal constructor(
    private val engine: PlaybackEngine,
    serial: CoroutineDispatcher = defaultSerialDispatcher(),
    callbacks: CoroutineDispatcher = defaultCallbackDispatcher(serial),
    private val tickMs: Long = POSITION_TICK_MS,
) {
    private val serialDispatcher = serial
    private val scope = CoroutineScope(SupervisorJob() + serial)
    private val callbackScope = CoroutineScope(scope.coroutineContext[Job]!! + callbacks)

    @Volatile
    private var disposed = false

    // ---- Intent: written by the public calls (any thread) and by engine events ----
    @Volatile private var wantPlaying = false

    /** Target (ms) of the latest seek not yet applied, or [NO_SEEK]. */
    @Volatile private var pendingSeek = NO_SEEK

    @Volatile private var reconcileQueued = false

    // ---- Engine-side state: only touched on the serialized context ----
    private var session: PlaybackSession? = null
    private var ready = false
    private var ended = false
    private var appliedPlaying = false
    private var appliedVolume = UNSET
    private var appliedRate = UNSET
    private var appliedSeekMode: SeekMode? = null
    private var appliedPreservesPitch: Boolean? = null
    private var appliedSkipSilence: Boolean? = null
    private var appliedEffects: Pair<Float, List<EqualizerBand>>? = null
    private var appliedLooping = false

    /** Written on the serialized context, read by [seekTo] to turn a slider value into a time. */
    @Volatile private var engineDurationMs = 0L

    /** A live stream's seekable window (positions), written on the serialized context; null otherwise. */
    @Volatile private var liveWindow: LongRange? = null

    /**
     * Ticks left before a seek that got no answer stops holding the position back, or 0 when no
     * seek is in flight. Engines may answer a burst of seeks with one completion (Media Foundation
     * and the browser coalesce them), so one completion ends them all.
     */
    private var seekHoldTicks = 0

    /** Where the latest seek was asked to land, published as is when it completes. */
    private var seekTargetMs = 0L

    /**
     * [SeekMode.KEY_FRAME_THEN_EXACT]: the target of the key-frame seek in flight, refined by an
     * exact one once it landed and no newer seek waits; [NO_SEEK] otherwise.
     */
    private var refineTargetMs = NO_SEEK

    /** The exact seek refining a key-frame one is in flight: the engine is back in key-frame mode after it. */
    private var refining = false

    /**
     * Ticks during which the position is still read after a pause, so the frozen value is the
     * engine's settled one rather than a read racing its pause; then nothing moves until play.
     */
    private var pauseSettleTicks = 0
    private var ticker: Job? = null

    /**
     * The next item, opened paused ahead of the end of the current one so the switch is near
     * gapless ([PRELOAD_MS]); swapped in at the end, dropped when the next item changes.
     */
    private var prepared: Prepared? = null

    private class Prepared(
        val index: Int,
        val session: PlaybackSession,
        /** Queued in the current session ([PlaybackSession.queuesNext]) rather than a session of its own. */
        val queued: Boolean = false,
        var info: MediaInfo? = null,
    )

    // ---- Playlist: written by the public calls, applied on the serialized context ----
    private val queue = PlayOrder()
    private val items: List<MediaItem> get() = queue.items
    private var index: Int
        get() = queue.index
        set(value) {
            queue.index = value
        }

    /**
     * Bumped by every open a public call asks for, on the caller's thread: from then on the events
     * of the sessions opened before are ignored, even those already queued behind the request.
     */
    @Volatile private var openRequest = 0

    /** The last [openRequest] the serialized context took up. */
    private var servedRequest = 0

    // ---- Observable state ----
    private var hasMediaState by mutableStateOf(false)
    public var hasMedia: Boolean
        get() = hasMediaState
        private set(value) {
            if (hasMediaState != value) {
                hasMediaState = value
            }
        }

    private var isPlayingState by mutableStateOf(false)
    public var isPlaying: Boolean
        get() = isPlayingState
        private set(value) {
            if (isPlayingState != value) {
                isPlayingState = value
            }
        }

    private var isLoadingState by mutableStateOf(false)
    public var isLoading: Boolean
        get() = isLoadingState
        private set(value) {
            if (isLoadingState != value) {
                isLoadingState = value
            }
        }

    private var errorState by mutableStateOf<VideoPlayerError?>(null)
    public var error: VideoPlayerError?
        get() = errorState
        private set(value) {
            if (errorState != value) {
                errorState = value
            }
        }

    /**
     * Receives every change of the discrete state ([PlayerTrace.State]) and every end / restart
     * ([PlayerTrace.Ended], [PlayerTrace.Restarted]), on the thread that caused it. For the
     * conformance runners, which compare these traces across platforms.
     */
    @InternalMediaPlayerApi
    @Volatile
    public var traceObserver: ((PlayerTrace) -> Unit)? = null

    private var lastTraced: PlayerTrace.State? = null

    /**
     * Emits the discrete state if it changed. Called only at the end of each step of the
     * serialized context (every public call posts one), so the trace is one entry per settled
     * state, never a half-applied one, and in one order.
     */
    private fun flushTrace() {
        val observer = traceObserver ?: return
        // An open asked for on another thread and not taken up yet is loading, whatever of its
        // reset this thread already sees: the trace never shows a half-applied open.
        val state =
            if (servedRequest != openRequest) {
                PlayerTrace.State(hasMedia = false, isLoading = true, isPlaying = false, error = null)
            } else {
                PlayerTrace.State(hasMediaState, isLoadingState, isPlayingState, errorState)
            }
        if (state != lastTraced) {
            lastTraced = state
            observer(state)
        }
    }

    private fun traceEvent(event: PlayerTrace) {
        flushTrace()
        traceObserver?.invoke(event)
    }

    public var currentTime: Double by mutableStateOf(0.0)
        private set
    public var duration: Double by mutableStateOf(0.0)
        private set
    public val metadata: VideoMetadata = VideoMetadata()

    /**
     * What the current session renders into, for the video player's surface: what the desktop
     * engine's video sink factory made, the engine's player or element elsewhere; null without
     * a session.
     */
    @InternalMediaPlayerApi
    public var videoOutput: Any? by mutableStateOf(null)
        private set

    /** Width of the video in pixels, as displayed (rotation applied); 0 without video. */
    public var videoWidth: Int by mutableStateOf(0)
        private set

    /** Height of the video in pixels, as displayed (rotation applied); 0 without video. */
    public var videoHeight: Int by mutableStateOf(0)
        private set

    public var sliderPos: Float by mutableStateOf(0f)
    public var userDragging: Boolean by mutableStateOf(false)
    private var repeatState by mutableStateOf(RepeatMode.OFF)

    /** What happens at the end of an item; [RepeatMode.ONE] is [loop]. */
    public var repeatMode: RepeatMode
        get() = repeatState
        set(value) {
            repeatState = value
            post { dropPrepared() }
            requestReconcile()
        }

    /** Whether the current item starts over at its end (`repeatMode == RepeatMode.ONE`). */
    public var loop: Boolean
        get() = repeatState == RepeatMode.ONE
        set(value) {
            repeatMode =
                if (value) {
                    RepeatMode.ONE
                } else if (repeatState == RepeatMode.ONE) {
                    RepeatMode.OFF
                } else {
                    repeatState
                }
        }

    private val loopState: Boolean get() = repeatState == RepeatMode.ONE

    /** The items [setPlaylist] gave; one item after [openUri]. */
    public var playlist: List<MediaItem> by mutableStateOf(emptyList())
        private set

    /** Index in [playlist] of the item playing, or -1 with no playlist. */
    public var currentIndex: Int by mutableStateOf(-1)
        private set

    private var shuffleState by mutableStateOf(false)

    /**
     * Plays the playlist in a random order, each item once per pass, starting from the current
     * one. Turning it off goes back to the playlist's order from the current item.
     */
    public var shuffle: Boolean
        get() = shuffleState
        set(value) {
            if (shuffleState == value) return
            shuffleState = value
            queue.reorder(value)
            post { dropPrepared() }
        }

    /** The tracks of the media playing: audio languages, video variants, subtitles. */
    public var tracks: List<MediaTrack> by mutableStateOf(emptyList())
        private set

    /**
     * The chapters of the media playing, in order: a Matroska / WebM file's (its default edition)
     * where the engine reads the container (Windows and the web for Matroska, through the demuxed
     * engine; Android for local and HTTP Matroska files). Empty when the media has none or the
     * engine cannot read them. Seek to one with [seekToMillis].
     */
    public var chapters: List<MediaChapter> by mutableStateOf(emptyList())
        private set

    /** The text of the selected subtitle track ([TrackType.TEXT]) showing now; empty otherwise. */
    public var cues: List<String> by mutableStateOf(emptyList())
        private set

    /**
     * The cues of the selected subtitle track showing now, as [cues] but with what the engine
     * knows of their styles, placement and pictures (image subtitles have an empty text):
     * Android, macOS, iOS, Linux and the web report them; a cue the engine only knows as text
     * has no span and the default layout. Their times are not set (they show now).
     */
    public var subtitleCues: List<SubtitleCue> by mutableStateOf(emptyList())
        private set

    /**
     * Plays [track]: that audio language, that video variant (no longer adaptive: see
     * [clearTrackSelection]), those subtitles ([cues]).
     */
    public fun selectTrack(track: MediaTrack) {
        if (disposed) return
        post { session?.takeIf { ready }?.selectTrack(track.id) }
    }

    /** Back to the engine's choice for [type]: adaptive video, the default audio, no subtitles. */
    public fun clearTrackSelection(type: TrackType) {
        if (disposed) return
        if (type == TrackType.TEXT) showCues(emptyList())
        post { session?.takeIf { ready }?.clearTrackSelection(type) }
    }

    private fun showCues(shown: List<SubtitleCue>) {
        subtitleCues = shown.filter { it.bitmap != null || it.text.isNotBlank() }
        cues = shown.mapNotNull { cue -> cue.text.takeIf { it.isNotEmpty() } }
    }

    /** Whether [next] has an item to go to. */
    public val hasNext: Boolean get() = nextIndex(currentIndex) >= 0

    /** Called with [currentIndex] when another item of the playlist starts, on the main thread when there is one. */
    @Volatile
    public var onItemChanged: ((Int) -> Unit)? = null

    /**
     * Called when playback reaches a timed metadata event of the stream (a DASH `EventStream`
     * event; ExoPlayer and dash.js deliver them, Media Foundation does not). On the main thread
     * when there is one.
     */
    public var onTimedMetadata: ((TimedMetadata) -> Unit)? = null

    private var volumeState by mutableStateOf(1f)
    public var volume: Float
        get() = volumeState
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            volumeState = clamped
            requestReconcile()
        }

    private var speedState by mutableStateOf(1f)
    public var playbackSpeed: Float
        get() = speedState
        set(value) {
            val clamped = value.coerceIn(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED)
            speedState = clamped
            requestReconcile()
        }

    private var preservesPitchState by mutableStateOf(true)

    /**
     * Whether a [playbackSpeed] other than 1 keeps the pitch (the default: voices stay natural) or
     * shifts it with the speed, as a tape would. Kept across opens. Media Foundation has no
     * setting: it keeps its own behaviour.
     */
    public var preservesPitch: Boolean
        get() = preservesPitchState
        set(value) {
            preservesPitchState = value
            requestReconcile()
        }

    private var skipSilenceState by mutableStateOf(false)

    /**
     * Whether silent passages are skipped (podcasts, lectures): the position jumps over them.
     * Off by default, kept across opens. ExoPlayer only; elsewhere it is ignored.
     */
    public var skipSilence: Boolean
        get() = skipSilenceState
        set(value) {
            skipSilenceState = value
            requestReconcile()
        }

    private var loudnessState by mutableStateOf(0f)

    /**
     * A gain added after decoding, in dB (0, the default, to [MAX_LOUDNESS_GAIN_DB]): quiet media
     * made louder, beyond [volume]'s 1. Kept across opens. Android `LoudnessEnhancer`, a WebAudio
     * `GainNode` on the web (media from another origin needs CORS there), our own audio effect in
     * Media Foundation.
     */
    public var loudnessGainDb: Float
        get() = loudnessState
        set(value) {
            loudnessState = value.coerceIn(0f, MAX_LOUDNESS_GAIN_DB)
            requestReconcile()
        }

    private var equalizerState by mutableStateOf<List<EqualizerBand>>(emptyList())

    /**
     * The equalizer: one peaking filter per band (gains clamped to ±[MAX_EQUALIZER_GAIN_DB]);
     * empty, the default, is flat. Kept across opens. Android maps the bands onto the device's own
     * `Equalizer` bands (each takes the gain of the nearest band asked for); the web and Media
     * Foundation filter at the frequencies asked for.
     */
    public var equalizer: List<EqualizerBand>
        get() = equalizerState
        set(value) {
            equalizerState =
                value.map { it.copy(gainDb = it.gainDb.coerceIn(-MAX_EQUALIZER_GAIN_DB, MAX_EQUALIZER_GAIN_DB)) }
            requestReconcile()
        }

    /** The RMS level of the audio output after the effects, in dBFS; null where it cannot be measured. */
    @InternalMediaPlayerApi
    public val outputLevelDb: Float? get() = session?.outputLevelDb

    private var seekModeState by mutableStateOf(SeekMode.EXACT)

    /**
     * How seeks land: [SeekMode.EXACT] (the frame containing the target, the default) or
     * [SeekMode.CLOSEST_SYNC] (the closest key frame: faster, the position then moves to it once
     * the seek landed) or [SeekMode.KEY_FRAME_THEN_EXACT] (the key frame at once, then the exact
     * frame). Kept across opens. Where the engine has no key-frame seek (Chrome), seeks
     * stay exact.
     */
    public var seekMode: SeekMode
        get() = seekModeState
        set(value) {
            seekModeState = value
            requestReconcile()
        }

    public val positionText: String get() = formatTime(currentTime)
    public val durationText: String get() = formatTime(duration)

    @Volatile
    public var onPlaybackEnded: (() -> Unit)? = null

    @Volatile
    public var onRestart: (() -> Unit)? = null

    /** Called with each [error] once it is set (with the final state), on the main thread when there is one. */
    @Volatile
    public var onError: ((VideoPlayerError) -> Unit)? = null

    /** Current position in milliseconds. */
    public val positionMs: Long get() = (currentTime * MILLIS).roundToLong()

    /** Whether the media is a live stream (no end; [duration] 0). */
    public var isLive: Boolean by mutableStateOf(false)
        private set

    private var bufferSnapshot: List<BufferedRange>? by mutableStateOf(null)

    /** Whether the current source can report ranges, including a known empty buffer. */
    public val isBufferedRangeSupported: Boolean get() = !disposed && hasMedia && bufferSnapshot != null

    /** Observable, ordered spans of buffered media in seconds. Gaps are preserved after a seek. */
    public val bufferedRanges: List<BufferedRange>
        get() = if (hasMedia && !disposed) bufferSnapshot.orEmpty() else emptyList()

    /**
     * Frames shown and dropped, and media buffered ahead, since the media opened: a snapshot, read
     * from the engine at each call (not a Compose state; poll it). Zero without media.
     */
    public val stats: PlaybackStats get() = session?.stats ?: PlaybackStats()

    /**
     * The frame on screen, at the video's own size (not the surface's), or null without video, or
     * where it cannot be read back (cross-origin media without CORS on the web, protected content).
     * Windows reads the decoded frame back from the GPU; Android copies the player's surface; the
     * web draws the element into a canvas.
     */
    public suspend fun captureFrame(): VideoFrame? {
        if (disposed) return null
        val s = withContext(serialDispatcher) { session?.takeIf { ready && videoWidth > 0 } } ?: return null
        return s.captureFrame()
    }

    /** Start of a live stream's seekable window (its DVR window), in ms; 0 otherwise. */
    public var seekableStartMs: Long by mutableStateOf(0L)
        private set

    /** End of a live stream's seekable window, in ms (the live edge); 0 otherwise. */
    public var seekableEndMs: Long by mutableStateOf(0L)
        private set

    /** Duration in milliseconds; 0 until the media is open, or when unknown (live streams). */
    public val durationMs: Long get() = (duration * MILLIS).roundToLong()

    // ---- Sources ----

    /** Opens [uri] (a URL, a file path or a `file:` URI), playing at once or paused at the start. */
    public fun openUri(
        uri: String,
        initializeplayerState: InitialPlayerState = InitialPlayerState.PLAY,
    ) {
        setPlaylist(listOf(MediaItem(uri)), 0, initializeplayerState)
    }

    /** Opens [uri], sending [headers] with every HTTP request for it (see [MediaItem.headers]). */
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

    /**
     * Replaces the playlist with [items] and opens the one at [startIndex], playing at once or
     * paused at its start. Each item then follows the previous one at its end (see [repeatMode],
     * [shuffle]); the next one is prepared ahead, so the switch is near gapless.
     */
    public fun setPlaylist(
        items: List<MediaItem>,
        startIndex: Int = 0,
        initializeplayerState: InitialPlayerState = InitialPlayerState.PLAY,
    ) {
        if (disposed || items.isEmpty()) return
        val start = startIndex.coerceIn(0, items.lastIndex)
        queue.set(items, start, shuffleState)
        playlist = items
        wantPlaying = initializeplayerState == InitialPlayerState.PLAY
        openIndex(start)
    }

    /** Opens a local file picked with FileKit. */
    public fun openFile(
        file: PlatformFile,
        initializeplayerState: InitialPlayerState = InitialPlayerState.PLAY,
    ) {
        openUri(file.getUri(), initializeplayerState)
    }

    /**
     * Opens a file bundled with the application (Android `assets/`, the iOS app bundle).
     *
     * @throws UnsupportedOperationException where the platform has no bundled assets
     */
    public fun openAsset(
        fileName: String,
        initializeplayerState: InitialPlayerState = InitialPlayerState.PLAY,
    ) {
        val uri =
            engine.assetUri(fileName)
                ?: throw UnsupportedOperationException("openAsset is not supported on this platform")
        openUri(uri, initializeplayerState)
    }

    /** Goes to the next item ([shuffle] and [repeatMode] apply); nothing when there is none. */
    public fun next() {
        if (disposed) return
        val next = nextIndex(index)
        if (next >= 0) openIndex(next)
    }

    /**
     * Goes back to the previous item within the first [PREVIOUS_RESTARTS_AFTER_MS] of the current
     * one, and to the start of the current one after that (or when it is the first).
     */
    public fun previous() {
        if (disposed || index < 0) return
        val previous = previousIndex(index)
        if (previous < 0 || positionMs > PREVIOUS_RESTARTS_AFTER_MS) seekToMillis(0) else openIndex(previous)
    }

    /** Opens the item at [index] of the playlist, keeping playing or paused as it was. */
    public fun skipTo(index: Int) {
        if (disposed || index !in items.indices) return
        openIndex(index)
    }

    private fun openIndex(target: Int) {
        val item = items[target]
        index = target
        currentIndex = target
        openRequest++
        resetForOpen()
        pendingSeek = NO_SEEK
        val request = openRequest
        post {
            servedRequest = request
            dropPrepared()
            openOnSerial(item)
        }
    }

    private fun nextIndex(from: Int): Int = queue.next(from, repeatState)

    private fun previousIndex(from: Int): Int = queue.previous(from, repeatState)

    private fun resetForOpen() {
        error = null
        isLoading = true
        hasMedia = false
        isPlaying = false
        sliderPos = 0f
        currentTime = 0.0
        duration = 0.0
        videoWidth = 0
        videoHeight = 0
        tracks = emptyList()
        chapters = emptyList()
        showCues(emptyList())
        isLive = false
        seekableStartMs = 0L
        seekableEndMs = 0L
        metadata.clear()
    }

    private fun openOnSerial(item: MediaItem) {
        closeSession()
        val listener = Listener()
        session =
            try {
                engine.open(item, listener)
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                logger.e { "open(${item.uri}) threw: $e" }
                fail(SessionErrorKind.Unknown, e.message ?: e.toString())
                null
            }
        listener.session = session
        videoOutput = session?.videoOutput
        ticker = scope.launch { tick() }
    }

    private fun dropPrepared() {
        val p = prepared ?: return
        prepared = null
        if (p.queued) p.session.clearNext() else p.session.release()
    }

    /** Opens the next item paused, ahead of the end of the current one. */
    private fun prepareNext() {
        // Looping the item: it is its own next one.
        if (loopState || prepared != null) return
        val next = nextIndex(index)
        if (next < 0 || next == index) return
        val current = session ?: return
        // Queued in the current session only with the same headers: its requests share them.
        if (current.queuesNext && items[next].headers == items.getOrNull(index)?.headers) {
            // The engine continues into it by itself, gaplessly.
            current.queueNext(items[next])
            prepared = Prepared(next, current, queued = true)
            return
        }
        val listener = Listener()
        val session =
            try {
                engine.open(items[next], listener)
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                logger.w { "preparing item $next threw: $e" }
                return
            }
        listener.session = session
        prepared = Prepared(next, session)
    }

    /**
     * Moves to item [next] at the end of the current one: swaps the prepared session in when it is
     * that item (ready already: no loading state in between), opens it otherwise.
     */
    private fun advanceTo(next: Int) {
        val p = prepared?.takeIf { it.index == next && !it.queued }
        if (p == null) dropPrepared() else prepared = null
        closeSession()
        index = next
        currentIndex = next
        sliderPos = 0f
        currentTime = 0.0
        wantPlaying = true
        if (p == null) {
            resetForOpen()
            openOnSerial(items[next])
        } else {
            session = p.session
            videoOutput = p.session.videoOutput
            ticker = scope.launch { tick() }
            val info = p.info
            if (info != null) {
                metadata.clear()
                ready(info)
            } else {
                resetForOpen()
            }
        }
        traceEvent(PlayerTrace.ItemChanged(next))
        onItemChanged?.let { cb -> callbackScope.launch { cb(next) } }
    }

    private fun closeSession() {
        bufferSnapshot = null
        ticker?.cancel()
        ticker = null
        session?.release()
        session = null
        videoOutput = null
        ready = false
        ended = false
        appliedPlaying = false
        appliedVolume = UNSET
        appliedRate = UNSET
        appliedSeekMode = null
        refineTargetMs = NO_SEEK
        refining = false
        appliedPreservesPitch = null
        appliedSkipSilence = null
        appliedEffects = null
        appliedLooping = false
        engineDurationMs = 0L
        liveWindow = null
        seekHoldTicks = 0
    }

    // ---- Transport ----
    //
    // Public calls only record the intent and ask for a reconcile; the serialized context applies
    // the difference between the intent and what the engine was told. A storm of calls therefore
    // costs a few engine calls, and the latest intent always wins.

    /** Starts or resumes playback (from the start once the end was reached). */
    public fun play() {
        if (disposed) return
        wantPlaying = true
        if (hasMedia) isPlaying = true
        requestReconcile()
    }

    /** Pauses playback; the position then names the frame on screen. */
    public fun pause() {
        if (disposed) return
        wantPlaying = false
        isPlaying = false
        requestReconcile()
    }

    /** Pauses and goes back to the start. */
    public fun stop() {
        if (disposed) return
        wantPlaying = false
        isPlaying = false
        if (hasMedia) {
            sliderPos = 0f
            currentTime = 0.0
            pendingSeek = 0L
        }
        requestReconcile()
    }

    /** Seeks to [value], a slider position between 0 and 1000 (the whole duration). */
    public fun seekTo(value: Float) {
        if (disposed || !hasMedia) return
        val v = value.coerceIn(0f, SLIDER_MAX)
        val window = liveWindow
        if (engineDurationMs <= 0L) {
            // A live stream seeks within its window (the slider spans it); without one, not at all.
            if (window !=
                null
            ) {
                seekToMillis(
                    window.first + ((window.last - window.first) * v.toDouble() / SLIDER_MAX).roundToLong(),
                )
            }
            return
        }
        sliderPos = v
        // In Double and rounded: a Float product truncated falls a millisecond short of a frame
        // start (60 000 ms × 8.333333 / 1000 → 499, not 500).
        val target = (engineDurationMs * v.toDouble() / SLIDER_MAX).roundToLong()
        // The position is that target from now on, the one the completed seek publishes again:
        // it does not move when the engine answers.
        currentTime = target / MILLIS
        pendingSeek = target
        requestReconcile()
    }

    /** Seeks to [positionMs], clamped to the duration. */
    public fun seekToMillis(positionMs: Long) {
        if (disposed || !hasMedia) return
        val window = liveWindow
        if (engineDurationMs <= 0L) {
            if (window == null) return
            val target = positionMs.coerceIn(window.first, window.last)
            currentTime = target / MILLIS
            sliderPos = windowSlider(target, window)
            pendingSeek = target
            requestReconcile()
            return
        }
        val total = engineDurationMs
        val target = positionMs.coerceIn(0L, total.coerceAtLeast(0L))
        currentTime = target / MILLIS
        sliderPos = if (total > 0) (target.toFloat() / total * SLIDER_MAX).coerceIn(0f, SLIDER_MAX) else 0f
        pendingSeek = target
        requestReconcile()
    }

    /** Starts a user-driven seek (a slider drag): moves [sliderPos] only, until [seekFinished]. */
    public fun seekStart(value: Float) {
        userDragging = true
        sliderPos = value
    }

    /** Commits the seek a [seekStart] began. */
    public fun seekFinished() {
        seekTo(sliderPos)
        userDragging = false
    }

    /** Restarts playback from the beginning, from any state (including the end). */
    public fun restart() {
        seekTo(0f)
        play()
    }

    private fun requestReconcile() {
        if (reconcileQueued) return
        reconcileQueued = true
        post { reconcile() }
    }

    /** Brings the engine to the intent: pause first, then the seek, then play. */
    private fun reconcile() {
        reconcileQueued = false
        val s = session ?: return
        if (!ready) return
        val volume = volumeState
        if (appliedVolume != volume) {
            s.setVolume(volume)
            appliedVolume = volume
        }
        val rate = speedState
        if (appliedRate != rate) {
            s.setRate(rate)
            appliedRate = rate
        }
        val pitch = preservesPitchState
        if (appliedPreservesPitch != pitch) {
            s.setPreservesPitch(pitch)
            appliedPreservesPitch = pitch
        }
        val skip = skipSilenceState
        if (appliedSkipSilence != skip) {
            s.setSkipSilence(skip)
            appliedSkipSilence = skip
        }
        val effects = loudnessState to equalizerState
        if (appliedEffects != effects) {
            s.setAudioEffects(effects.first, effects.second)
            appliedEffects = effects
        }
        val mode = seekModeState
        if (appliedSeekMode != mode) {
            // An engine knows two modes: the refined one starts with a key-frame seek.
            s.setSeekMode(if (mode == SeekMode.KEY_FRAME_THEN_EXACT) SeekMode.CLOSEST_SYNC else mode)
            appliedSeekMode = mode
            refineTargetMs = NO_SEEK
            refining = false
        }
        val looping = loopState
        if (s.loopsNatively && appliedLooping != looping) {
            s.setLooping(looping)
            appliedLooping = looping
        }
        val play = wantPlaying
        if (!play && appliedPlaying) {
            s.pause()
            appliedPlaying = false
            pauseSettleTicks = PAUSE_SETTLE_TICKS
        }
        val seek = pendingSeek
        if (seek != NO_SEEK) {
            pendingSeek = NO_SEEK
            if (engineDurationMs > 0L || liveWindow != null) {
                ended = false
                seekOnSerial(seek)
            }
        }
        if (play && !appliedPlaying) {
            if (ended) {
                ended = false
                seekOnSerial(0L)
                sliderPos = 0f
                currentTime = 0.0
            }
            s.play()
            appliedPlaying = true
        }
        isPlaying = appliedPlaying
    }

    private fun seekOnSerial(positionMs: Long) {
        val s = session ?: return
        seekHoldTicks = SEEK_HOLD_TICKS
        pauseSettleTicks = 0
        val window = liveWindow
        seekTargetMs =
            if (engineDurationMs <= 0L && window != null) {
                positionMs.coerceIn(window.first, window.last)
            } else {
                positionMs.coerceIn(0L, engineDurationMs.coerceAtLeast(0L))
            }
        if (appliedSeekMode == SeekMode.KEY_FRAME_THEN_EXACT && s.seeksToKeyFrames) {
            if (refining) {
                s.setSeekMode(SeekMode.CLOSEST_SYNC)
                refining = false
            }
            refineTargetMs = seekTargetMs
        }
        s.seekTo(seekTargetMs)
    }

    /**
     * A [SeekMode.KEY_FRAME_THEN_EXACT] key-frame seek landed: seeks again, exactly, unless a newer
     * seek already waits. Returns whether it did.
     */
    private fun refineSeek(): Boolean {
        val s = session ?: return false
        if (refining) {
            // The exact seek landed: the next seek starts with a key frame again.
            s.setSeekMode(SeekMode.CLOSEST_SYNC)
            refining = false
            return false
        }
        val target = refineTargetMs
        refineTargetMs = NO_SEEK
        if (target == NO_SEEK || pendingSeek != NO_SEEK) return false
        s.setSeekMode(SeekMode.EXACT)
        refining = true
        seekHoldTicks = SEEK_HOLD_TICKS
        s.seekTo(target)
        return true
    }

    /** Clears [error]. */
    public fun clearError() {
        error = null
    }

    /** Empties the platform's media cache, where it has one (Android, iOS). */
    public fun clearCache() {
        engine.clearCache()
    }

    /** Releases the engine and every resource; the state must not be used afterwards. */
    public fun dispose() {
        if (disposed) return
        disposed = true
        bufferSnapshot = null
        isPlaying = false
        // Released on the serialized context, after the commands already queued: none of
        // them can reach a released session, and no event is handled afterwards.
        scope.launch {
            dropPrepared()
            closeSession()
            scope.cancel()
        }
    }

    // ---- Engine events ----

    private inner class Listener : SessionListener {
        // Set right after open() returns; events reported from inside open() are queued
        // behind that assignment on the serialized context, so they still match.
        var session: PlaybackSession? = null

        /** The open this listener's session belongs to; a newer one silences it. */
        private val generation = openRequest

        private fun isCurrentOpen(): Boolean = generation == openRequest && session != null

        private fun current(block: () -> Unit) {
            if (disposed) return
            post {
                if (isCurrentOpen() && session === this@MediaPlaybackState.session) block()
            }
        }

        /** The prepared next item: only its readiness and its failure matter until it plays. */
        private fun preparedOne(block: (Prepared) -> Unit) {
            if (disposed) return
            post {
                val p = prepared
                if (isCurrentOpen() && p != null && !p.queued && p.session === session) block(p)
            }
        }

        override fun onItemTransition(info: MediaInfo) = current { itemTransition(info) }

        override fun onTracks(tracks: List<MediaTrack>) = current { this@MediaPlaybackState.tracks = tracks }

        override fun onChapters(chapters: List<MediaChapter>) = current { this@MediaPlaybackState.chapters = chapters }

        override fun onCues(cues: List<String>) = current { showCues(cues.map { SubtitleCue(0, 0, it) }) }

        override fun onStyledCues(cues: List<SubtitleCue>) = current { showCues(cues) }

        override fun onTimedMetadata(metadata: TimedMetadata) =
            current { onTimedMetadata?.let { cb -> callbackScope.launch { cb(metadata) } } }

        override fun onReady(info: MediaInfo) {
            preparedOne { it.info = info }
            current { ready(info) }
        }

        override fun onBuffering(buffering: Boolean) = current { if (ready) isLoading = buffering }

        override fun onSeekCompleted(positionMs: Long) =
            current {
                // The contract's position after a seek is the one asked for, to the millisecond:
                // engines land within a frame of it and report that differently.
                // A newer seek still waiting to be applied owns the position: publishing this one
                // would move the slider back to a target the user already left.
                if (pendingSeek != NO_SEEK) return@current
                // The key frame of a refined seek is on screen: the position already reads the
                // target, and holds it while the exact seek runs.
                if (appliedSeekMode == SeekMode.KEY_FRAME_THEN_EXACT && refineSeek()) return@current
                seekHoldTicks = 0
                // A key-frame seek lands where the key frame is: that is the position.
                val keyFrame = appliedSeekMode == SeekMode.CLOSEST_SYNC && session?.seeksToKeyFrames == true
                if (!userDragging) publishPosition(if (keyFrame) positionMs else seekTargetMs)
            }

        override fun onEnded() = current { ended() }

        override fun onLooped() = current { looped() }

        override fun onPausedByEngine() =
            current {
                if (!ready || ended) return@current
                wantPlaying = false
                appliedPlaying = false
                isPlaying = false
            }

        override fun onVideoSize(
            width: Int,
            height: Int,
        ) = current { videoSize(width, height) }

        override fun onError(
            kind: SessionErrorKind,
            message: String,
        ) {
            // A next item that fails while prepared is opened again when it is its turn, and
            // reports its error then.
            preparedOne { dropPrepared() }
            current { fail(kind, message) }
        }

        override fun onCodecError(
            message: String,
            codec: String?,
            remedies: List<CodecRemedy>,
        ) {
            preparedOne { dropPrepared() }
            current { fail(SessionErrorKind.Codec, message, codec, remedies) }
        }
    }

    private fun ready(info: MediaInfo) {
        if (ready) return
        ready = true
        applyInfo(info)
        if (engineDurationMs <= 0L) session?.let(::updateLiveWindow)
        // Applied before hasMedia is published: a reader on another thread that sees the media
        // ready sees its playing state with it (an open with PLAY is playing at once).
        reconcile()
        isLoading = false
        hasMedia = true
    }

    /** The engine moved on to the item it had queued, in the same session: no loading in between. */
    private fun itemTransition(info: MediaInfo) {
        val next = prepared?.takeIf { it.queued }?.index ?: nextIndex(index)
        prepared = null
        if (next < 0) return
        index = next
        currentIndex = next
        ended = false
        seekHoldTicks = 0
        pauseSettleTicks = 0
        metadata.clear()
        applyInfo(info)
        publishPosition(0L)
        traceEvent(PlayerTrace.ItemChanged(next))
        onItemChanged?.let { cb -> callbackScope.launch { cb(next) } }
    }

    private fun applyInfo(info: MediaInfo) {
        engineDurationMs = info.durationMs.coerceAtLeast(0L)
        duration = engineDurationMs / MILLIS
        session?.let(::updateBufferedRanges)
        metadata.apply {
            title = info.title
            this.duration = engineDurationMs.takeIf { it > 0 }
            mimeType = info.mimeType
            bitrate = info.bitrate
            frameRate = info.frameRate
            audioChannels = info.audioChannels
            audioSampleRate = info.audioSampleRate
        }
        videoSize(info.width, info.height)
    }

    private fun videoSize(
        width: Int,
        height: Int,
    ) {
        metadata.width = width.takeIf { it > 0 }
        metadata.height = height.takeIf { it > 0 }
        videoWidth = width.coerceAtLeast(0)
        videoHeight = height.coerceAtLeast(0)
    }

    /** A native loop wrapped: the same bookkeeping as the seek-back loop below, without the seek. */
    private fun looped() {
        if (!ready) return
        seekHoldTicks = 0
        publishPosition(0L)
        traceEvent(PlayerTrace.Restarted)
        onRestart?.let { cb -> callbackScope.launch { cb() } }
    }

    private fun ended() {
        if (!ready || ended) return
        val next = if (loopState) -1 else nextIndex(index)
        if (next >= 0 && next != index) {
            advanceTo(next)
            return
        }
        if (loopState || next == index) {
            seekOnSerial(0L)
            session?.play()
            sliderPos = 0f
            currentTime = 0.0
            wantPlaying = true
            appliedPlaying = true
            isPlaying = true
            traceEvent(PlayerTrace.Restarted)
            onRestart?.let { cb -> callbackScope.launch { cb() } }
        } else {
            ended = true
            wantPlaying = false
            session?.pause()
            appliedPlaying = false
            isPlaying = false
            sliderPos = SLIDER_MAX
            currentTime = duration
            traceEvent(PlayerTrace.Ended)
            onPlaybackEnded?.let { cb -> callbackScope.launch { cb() } }
        }
    }

    private fun fail(
        kind: SessionErrorKind,
        message: String,
        codec: String? = null,
        remedies: List<CodecRemedy> = emptyList(),
    ) {
        logger.w { "playback error ($kind): $message" }
        closeSession()
        wantPlaying = false
        // The other states first: whoever sees the error sees the final state with it.
        isLoading = false
        isPlaying = false
        hasMedia = false
        val failure =
            when (kind) {
                SessionErrorKind.Source -> VideoPlayerError.SourceError(message)
                SessionErrorKind.Network -> VideoPlayerError.NetworkError(message)
                SessionErrorKind.Codec -> VideoPlayerError.CodecError(message, codec, remedies)
                SessionErrorKind.Unknown -> VideoPlayerError.UnknownError(message)
            }
        error = failure
        onError?.let { cb -> callbackScope.launch { cb(failure) } }
    }

    // ---- Position ----

    private fun updateBufferedRanges(session: PlaybackSession) {
        bufferSnapshot = session.bufferedRanges?.let { normalizeBufferedRanges(it, duration) }
    }

    private suspend fun tick() {
        var sinceBufferRead = 0L
        while (scope.isActive) {
            delay(tickMs)
            val s = session ?: return
            sinceBufferRead += tickMs
            if (ready && !ended && sinceBufferRead >= BUFFER_POLL_MS) {
                updateBufferedRanges(s)
                sinceBufferRead = 0
            }
            when {
                seekHoldTicks > 0 -> seekHoldTicks--
                !ready || ended || userDragging -> Unit
                appliedPlaying -> {
                    if (engineDurationMs <= 0L) updateLiveWindow(s)
                    val position = s.positionMs
                    publishPosition(position)
                    if (engineDurationMs > 0 && engineDurationMs - position <= PRELOAD_MS) prepareNext()
                }
                pauseSettleTicks > 0 -> {
                    pauseSettleTicks--
                    // Paused, the position is the frame on screen: they must name the same frame.
                    publishPosition(s.displayedFrameMs ?: s.positionMs)
                }
            }
        }
    }

    /** A live stream's window, as the engine has it now. */
    private fun updateLiveWindow(s: PlaybackSession) {
        val window = s.seekableMs?.takeIf { it.last > it.first }
        liveWindow = window
        isLive = true
        seekableStartMs = window?.first ?: 0L
        seekableEndMs = window?.last ?: 0L
    }

    private fun windowSlider(
        positionMs: Long,
        window: LongRange,
    ): Float =
        ((positionMs - window.first).toFloat() / (window.last - window.first) * SLIDER_MAX).coerceIn(0f, SLIDER_MAX)

    private fun publishPosition(positionMs: Long) {
        val window = liveWindow
        if (engineDurationMs <= 0L && window != null) {
            currentTime = positionMs / MILLIS
            sliderPos = windowSlider(positionMs, window)
            return
        }
        val pos = positionMs.coerceIn(0L, if (engineDurationMs > 0) engineDurationMs else Long.MAX_VALUE)
        currentTime = pos / MILLIS
        sliderPos =
            if (engineDurationMs > 0) (pos.toFloat() / engineDurationMs * SLIDER_MAX).coerceIn(0f, SLIDER_MAX) else 0f
    }

    // Public calls check `disposed` before posting; once dispose() has run its release the
    // scope is cancelled, so anything still posted is dropped.
    private fun post(block: () -> Unit) {
        scope.launch {
            block()
            flushTrace()
        }
    }
}

/** How long before the end of an item the next one is opened, for a near-gapless switch. */
internal const val PRELOAD_MS: Long = 3_000L

/** [MediaPlaybackState.previous] goes to the previous item within this much of the current one. */
public const val PREVIOUS_RESTARTS_AFTER_MS: Long = 3_000L

/** Slowest supported [MediaPlaybackState.playbackSpeed]. */
public const val MIN_PLAYBACK_SPEED: Float = 0.25f

/** Fastest supported [MediaPlaybackState.playbackSpeed]. */
public const val MAX_PLAYBACK_SPEED: Float = 2.0f

/**
 * Creates the platform's [MediaPlaybackState]: Media Foundation on Windows, AVFoundation on
 * macOS and iOS, Media3 ExoPlayer on Android, an HTML media element on the web.
 *
 * @param audioMode how the player's audio mixes with other apps (mobile).
 * @param cacheConfig on-disk caching of streamed media (Android and iOS).
 * @param audioOnly plays the sound of any media without decoding its picture (an audio player):
 *   [MediaPlaybackState.videoWidth] stays 0 and no video track plays.
 */
public expect fun createMediaPlaybackState(
    audioMode: AudioMode = AudioMode(),
    cacheConfig: CacheConfig = CacheConfig(),
    audioOnly: Boolean = false,
): MediaPlaybackState

/** One call at a time, in submission order, off the caller's thread. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun defaultSerialDispatcher(): CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)

/** The main thread when the platform has one (Android, iOS, web, a Nucleus app), else [fallback]. */
internal fun defaultCallbackDispatcher(fallback: CoroutineDispatcher): CoroutineDispatcher =
    try {
        Dispatchers.Main.also { it.isDispatchNeeded(EmptyCoroutineContext) }
    } catch (
        @Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception,
    ) {
        fallback
    }

private fun VideoMetadata.clear() {
    title = null
    duration = null
    width = null
    height = null
    bitrate = null
    frameRate = null
    mimeType = null
    audioChannels = null
    audioSampleRate = null
}
