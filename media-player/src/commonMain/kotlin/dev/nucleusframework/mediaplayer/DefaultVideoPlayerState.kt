package dev.nucleusframework.mediaplayer

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import dev.nucleusframework.mediaplayer.engine.MediaInfo
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener
import dev.nucleusframework.mediaplayer.util.DEFAULT_ASPECT_RATIO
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
import kotlin.concurrent.Volatile
import kotlin.coroutines.EmptyCoroutineContext

private val logger = TaggedLogger("VideoPlayer")

/** How often the position is read from the engine while media is loaded. */
internal const val POSITION_TICK_MS: Long = 100L

private const val SLIDER_MAX = 1000f
private const val MILLIS = 1000.0
private const val NO_SEEK = -1f

/** 3 s of ticks: how long an unanswered seek may hold the position back. */
private const val SEEK_HOLD_TICKS = 30

/** Reads after a pause before the position freezes: 200 ms. */
private const val PAUSE_SETTLE_TICKS = 2
private const val UNSET = -1f

/**
 * The [VideoPlayerState] of every platform. All of its behaviour is defined here, once, and
 * the platform only supplies a [PlaybackEngine]: that is what keeps the players identical
 * (see `docs/internals/media-player.md`, "Contract", which every rule below implements).
 *
 * Public calls are safe from any thread. Each one updates the state you read right away
 * (so `isPlaying` is `true` as soon as [play] returns) and queues its engine command on a
 * serialized context, where the engine's events are handled too, in the order they
 * happened. [onPlaybackEnded] and [onRestart] run on the main thread when there is one.
 */
@OptIn(InternalMediaPlayerApi::class)
@Stable
public open class DefaultVideoPlayerState internal constructor(
    private val engine: PlaybackEngine,
    serial: CoroutineDispatcher = defaultSerialDispatcher(),
    callbacks: CoroutineDispatcher = defaultCallbackDispatcher(serial),
    private val tickMs: Long = POSITION_TICK_MS,
) : VideoPlayerState {
    private val scope = CoroutineScope(SupervisorJob() + serial)
    private val callbackScope = CoroutineScope(scope.coroutineContext[Job]!! + callbacks)

    @Volatile
    private var disposed = false

    // ---- Intent: written by the public calls (any thread) and by engine events ----
    @Volatile private var wantPlaying = false

    /** Slider value (0..1000) of the latest seek not yet applied, or [NO_SEEK]. */
    @Volatile private var pendingSeek = NO_SEEK

    @Volatile private var reconcileQueued = false

    // ---- Engine-side state: only touched on the serialized context ----
    private var session: PlaybackSession? = null
    private var ready = false
    private var ended = false
    private var appliedPlaying = false
    private var appliedVolume = UNSET
    private var appliedRate = UNSET
    private var appliedLooping = false
    private var durationMs = 0L

    /**
     * Ticks left before a seek that got no answer stops holding the position back, or 0 when no
     * seek is in flight. Engines may answer a burst of seeks with one completion (Media Foundation
     * and the browser coalesce them), so one completion ends them all.
     */
    private var seekHoldTicks = 0

    /** Where the latest seek was asked to land, published as is when it completes. */
    private var seekTargetMs = 0L

    /**
     * Ticks during which the position is still read after a pause, so the frozen value is the
     * engine's settled one rather than a read racing its pause; then nothing moves until play.
     */
    private var pauseSettleTicks = 0
    private var ticker: Job? = null

    // ---- Observable state ----
    private var hasMediaState by mutableStateOf(false)
    final override var hasMedia: Boolean
        get() = hasMediaState
        private set(value) {
            if (hasMediaState != value) {
                hasMediaState = value
            }
        }

    private var isPlayingState by mutableStateOf(false)
    final override var isPlaying: Boolean
        get() = isPlayingState
        private set(value) {
            if (isPlayingState != value) {
                isPlayingState = value
            }
        }

    private var isLoadingState by mutableStateOf(false)
    final override var isLoading: Boolean
        get() = isLoadingState
        private set(value) {
            if (isLoadingState != value) {
                isLoadingState = value
            }
        }

    private var errorState by mutableStateOf<VideoPlayerError?>(null)
    final override var error: VideoPlayerError?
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
        val state = PlayerTrace.State(hasMediaState, isLoadingState, isPlayingState, errorState)
        if (state != lastTraced) {
            lastTraced = state
            observer(state)
        }
    }

    private fun traceEvent(event: PlayerTrace) {
        flushTrace()
        traceObserver?.invoke(event)
    }

    final override var currentTime: Double by mutableStateOf(0.0)
        private set
    final override var duration: Double by mutableStateOf(0.0)
        private set
    override val metadata: VideoMetadata = VideoMetadata()

    /** The current session's [PlaybackSession.videoOutput], for the platform's surface. */
    internal var videoOutput: Any? by mutableStateOf(null)
        private set
    final override var aspectRatio: Float by mutableStateOf(DEFAULT_ASPECT_RATIO)
        private set

    override var sliderPos: Float by mutableStateOf(0f)
    override var userDragging: Boolean by mutableStateOf(false)
    private var loopState by mutableStateOf(false)
    override var loop: Boolean
        get() = loopState
        set(value) {
            loopState = value
            requestReconcile()
        }
    override var isFullscreen: Boolean by mutableStateOf(false)

    private var volumeState by mutableStateOf(1f)
    override var volume: Float
        get() = volumeState
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            volumeState = clamped
            requestReconcile()
        }

    private var speedState by mutableStateOf(1f)
    override var playbackSpeed: Float
        get() = speedState
        set(value) {
            val clamped = value.coerceIn(VideoPlayerState.MIN_PLAYBACK_SPEED, VideoPlayerState.MAX_PLAYBACK_SPEED)
            speedState = clamped
            requestReconcile()
        }

    override val positionText: String get() = formatTime(currentTime)
    override val durationText: String get() = formatTime(duration)

    @Volatile
    override var onPlaybackEnded: (() -> Unit)? = null

    @Volatile
    override var onRestart: (() -> Unit)? = null

    // ---- Subtitles: pure state, rendered by the common subtitle layer ----
    override var subtitlesEnabled: Boolean by mutableStateOf(false)
    override var currentSubtitleTrack: SubtitleTrack? by mutableStateOf(null)
    override val availableSubtitleTracks: MutableList<SubtitleTrack> = mutableListOf()
    override var subtitleTextStyle: TextStyle by mutableStateOf(
        TextStyle(color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Normal),
    )
    override var subtitleBackgroundColor: Color by mutableStateOf(Color.Black.copy(alpha = 0.5f))

    override fun selectSubtitleTrack(track: SubtitleTrack?) {
        currentSubtitleTrack = track
        subtitlesEnabled = track != null
    }

    override fun disableSubtitles() {
        subtitlesEnabled = false
        currentSubtitleTrack = null
    }

    // ---- Sources ----

    override fun openUri(
        uri: String,
        initializeplayerState: InitialPlayerState,
    ) {
        if (disposed) return
        resetForOpen()
        wantPlaying = initializeplayerState == InitialPlayerState.PLAY
        pendingSeek = NO_SEEK
        post { openOnSerial(uri) }
    }

    override fun openFile(
        file: PlatformFile,
        initializeplayerState: InitialPlayerState,
    ) {
        openUri(file.getUri(), initializeplayerState)
    }

    override fun openAsset(
        fileName: String,
        initializeplayerState: InitialPlayerState,
    ) {
        val uri =
            engine.assetUri(fileName)
                ?: throw UnsupportedOperationException("openAsset is not supported on this platform")
        openUri(uri, initializeplayerState)
    }

    private fun resetForOpen() {
        error = null
        isLoading = true
        hasMedia = false
        isPlaying = false
        sliderPos = 0f
        currentTime = 0.0
        duration = 0.0
        aspectRatio = DEFAULT_ASPECT_RATIO
        metadata.clear()
    }

    private fun openOnSerial(uri: String) {
        closeSession()
        val listener = Listener()
        session =
            try {
                engine.open(uri, listener)
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                logger.e { "open($uri) threw: $e" }
                fail(SessionErrorKind.Unknown, e.message ?: e.toString())
                null
            }
        listener.session = session
        videoOutput = session?.videoOutput
        ticker = scope.launch { tick() }
    }

    private fun closeSession() {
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
        appliedLooping = false
        durationMs = 0L
        seekHoldTicks = 0
    }

    // ---- Transport ----
    //
    // Public calls only record the intent and ask for a reconcile; the serialized context applies
    // the difference between the intent and what the engine was told. A storm of calls therefore
    // costs a few engine calls, and the latest intent always wins.

    override fun play() {
        if (disposed) return
        wantPlaying = true
        if (hasMedia) isPlaying = true
        requestReconcile()
    }

    override fun pause() {
        if (disposed) return
        wantPlaying = false
        isPlaying = false
        requestReconcile()
    }

    override fun stop() {
        if (disposed) return
        wantPlaying = false
        isPlaying = false
        if (hasMedia) {
            sliderPos = 0f
            currentTime = 0.0
            pendingSeek = 0f
        }
        requestReconcile()
    }

    override fun seekTo(value: Float) {
        if (disposed || !hasMedia) return
        val v = value.coerceIn(0f, SLIDER_MAX)
        sliderPos = v
        currentTime = duration * v / SLIDER_MAX
        pendingSeek = v
        requestReconcile()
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
            if (durationMs > 0L) {
                ended = false
                seekOnSerial((durationMs * seek / SLIDER_MAX).toLong())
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
        seekTargetMs = positionMs.coerceIn(0L, durationMs.coerceAtLeast(0L))
        s.seekTo(seekTargetMs)
    }

    override fun toggleFullscreen() {
        isFullscreen = !isFullscreen
    }

    override fun clearError() {
        error = null
    }

    override fun clearCache() {
        engine.clearCache()
    }

    override fun dispose() {
        if (disposed) return
        disposed = true
        isPlaying = false
        // Released on the serialized context, after the commands already queued: none of
        // them can reach a released session, and no event is handled afterwards.
        scope.launch {
            closeSession()
            scope.cancel()
        }
    }

    // ---- Engine events ----

    private inner class Listener : SessionListener {
        // Set right after open() returns; events reported from inside open() are queued
        // behind that assignment on the serialized context, so they still match.
        var session: PlaybackSession? = null

        private fun current(block: () -> Unit) {
            if (disposed) return
            post {
                if (session != null && session === this@DefaultVideoPlayerState.session) block()
            }
        }

        override fun onReady(info: MediaInfo) = current { ready(info) }

        override fun onBuffering(buffering: Boolean) = current { if (ready) isLoading = buffering }

        override fun onSeekCompleted(positionMs: Long) =
            current {
                // The contract's position after a seek is the one asked for, to the millisecond:
                // engines land within a frame of it and report that differently.
                // A newer seek still waiting to be applied owns the position: publishing this one
                // would move the slider back to a target the user already left.
                if (pendingSeek != NO_SEEK) return@current
                seekHoldTicks = 0
                if (!userDragging) publishPosition(seekTargetMs)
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
        ) = current { fail(kind, message) }
    }

    private fun ready(info: MediaInfo) {
        if (ready) return
        ready = true
        durationMs = info.durationMs.coerceAtLeast(0L)
        duration = durationMs / MILLIS
        metadata.apply {
            title = info.title
            this.duration = durationMs.takeIf { it > 0 }
            mimeType = info.mimeType
            bitrate = info.bitrate
            frameRate = info.frameRate
            audioChannels = info.audioChannels
            audioSampleRate = info.audioSampleRate
        }
        videoSize(info.width, info.height)
        hasMedia = true
        isLoading = false
        reconcile()
    }

    private fun videoSize(
        width: Int,
        height: Int,
    ) {
        metadata.width = width.takeIf { it > 0 }
        metadata.height = height.takeIf { it > 0 }
        aspectRatio = if (width > 0 && height > 0) width.toFloat() / height else DEFAULT_ASPECT_RATIO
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
        if (loopState) {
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
    ) {
        logger.w { "playback error ($kind): $message" }
        closeSession()
        wantPlaying = false
        // The other states first: whoever sees the error sees the final state with it.
        isLoading = false
        isPlaying = false
        hasMedia = false
        error =
            when (kind) {
                SessionErrorKind.Source -> VideoPlayerError.SourceError(message)
                SessionErrorKind.Network -> VideoPlayerError.NetworkError(message)
                SessionErrorKind.Codec -> VideoPlayerError.CodecError(message)
                SessionErrorKind.Unknown -> VideoPlayerError.UnknownError(message)
            }
    }

    // ---- Position ----

    private suspend fun tick() {
        while (scope.isActive) {
            delay(tickMs)
            val s = session ?: return
            when {
                seekHoldTicks > 0 -> seekHoldTicks--
                !ready || ended || userDragging -> Unit
                appliedPlaying -> publishPosition(s.positionMs)
                pauseSettleTicks > 0 -> {
                    pauseSettleTicks--
                    // Paused, the position is the frame on screen: they must name the same frame.
                    publishPosition(s.displayedFrameMs ?: s.positionMs)
                }
            }
        }
    }

    private fun publishPosition(positionMs: Long) {
        val pos = positionMs.coerceIn(0L, if (durationMs > 0) durationMs else Long.MAX_VALUE)
        currentTime = pos / MILLIS
        sliderPos = if (durationMs > 0) (pos.toFloat() / durationMs * SLIDER_MAX).coerceIn(0f, SLIDER_MAX) else 0f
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
