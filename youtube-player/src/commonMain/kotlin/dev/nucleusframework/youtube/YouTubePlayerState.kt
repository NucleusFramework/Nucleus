package dev.nucleusframework.youtube

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlin.math.roundToInt

/**
 * State and controls of a YouTube player shown by [YouTubePlayerSurface]: what plays, where it
 * stands, and the calls that drive it.
 *
 * Calls made before the player is up (no surface yet, page still loading) are not lost: the state
 * keeps what was asked (video, position, play or pause, volume, speed) and the player starts from
 * it. A surface that leaves the composition and comes back resumes the video where it was.
 *
 * Read and call from the main thread; every property is snapshot state.
 *
 * @param videoId Video to load first (an 11-character YouTube id, see [youTubeVideoId]).
 * @param startSeconds Where that video starts.
 * @param autoplay Whether that video plays as soon as the player is up, instead of showing its thumbnail.
 */
@Stable
@Suppress("TooManyFunctions") // One function per player control.
public class YouTubePlayerState(
    videoId: String? = null,
    startSeconds: Double = 0.0,
    autoplay: Boolean = false,
) {
    /** The video loaded, or null before the first [load]. */
    public var videoId: String? by mutableStateOf(videoId)
        private set

    /** Where the video stands, as the player last reported it. */
    public var playbackState: YouTubePlaybackState by mutableStateOf(YouTubePlaybackState.UNSTARTED)
        private set

    /** Whether the player is up and takes commands right away. */
    public var isReady: Boolean by mutableStateOf(false)
        private set

    /** Current position, in seconds. */
    public var currentTime: Double by mutableStateOf(startSeconds.coerceAtLeast(0.0))
        private set

    /** Length of the video in seconds, 0 until the player knows it. */
    public var duration: Double by mutableStateOf(0.0)
        private set

    /** Fraction of the video buffered, from 0 to 1. */
    public var bufferedFraction: Float by mutableStateOf(0f)
        private set

    /** Why the video cannot play, or null. Cleared by the next [load]. */
    public var error: YouTubePlayerError? by mutableStateOf(null)
        private set

    /** Whether the video plays. */
    public val isPlaying: Boolean get() = playbackState == YouTubePlaybackState.PLAYING

    /** Whether the player waits: page or video still loading, or buffering. */
    public val isLoading: Boolean
        get() =
            error == null &&
                videoId != null &&
                (!isReady || playbackState == YouTubePlaybackState.BUFFERING)

    /** Volume, from 0 to 1 (the player's 0–100). */
    public var volume: Float
        get() = volumeState
        set(value) {
            volumeState = value.coerceIn(0f, 1f)
            command("volume(${(volumeState * MAX_YT_VOLUME).roundToInt()})")
        }

    /** Whether the sound is muted, [volume] kept. */
    public var isMuted: Boolean
        get() = mutedState
        set(value) {
            mutedState = value
            command("mute($value)")
        }

    /**
     * Playback speed. YouTube rounds it down to a rate the video supports (0.25 to 2 for most
     * videos); this property then holds the rate actually applied.
     */
    public var playbackSpeed: Float
        get() = speedState
        set(value) {
            speedState = value.coerceIn(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED)
            command("rate(${jsNumber(speedState.toDouble())})")
        }

    /** Whether the video starts over when it ends instead of stopping in [YouTubePlaybackState.ENDED]. */
    public var loop: Boolean by mutableStateOf(false)

    /** Called on the main thread when the video plays to its end, [loop] off. */
    public var onPlaybackEnded: (() -> Unit)? = null

    private var volumeState by mutableStateOf(1f)
    private var mutedState by mutableStateOf(false)
    private var speedState by mutableStateOf(1f)

    /** Whether the video should play: the last of play/pause asked, or seen played by the user. */
    private var wantsPlay = autoplay

    /** Runs a script in the player page while a surface shows this state; the callback gets its result. */
    private var page: ((String, ((String) -> Unit)?) -> Unit)? = null

    /**
     * Loads [videoId] at [startSeconds] and plays it, or with [autoplay] false shows its thumbnail
     * until [play]. Accepts an id only, see [youTubeVideoId] for a URL.
     */
    public fun load(
        videoId: String,
        startSeconds: Double = 0.0,
        autoplay: Boolean = true,
    ) {
        this.videoId = videoId
        error = null
        currentTime = startSeconds.coerceAtLeast(0.0)
        duration = 0.0
        bufferedFraction = 0f
        playbackState = YouTubePlaybackState.UNSTARTED
        wantsPlay = autoplay
        command(loadScript())
    }

    /** Plays the video loaded, or resumes it. */
    public fun play() {
        wantsPlay = true
        command("play()")
    }

    /** Pauses the video. */
    public fun pause() {
        wantsPlay = false
        command("pause()")
    }

    /** Plays the video when paused, pauses it when it plays. */
    public fun togglePlayPause() {
        if (isPlaying || (wantsPlay && playbackState == YouTubePlaybackState.BUFFERING)) pause() else play()
    }

    /** Stops the video and stops loading it; [play] starts it over. */
    public fun stop() {
        wantsPlay = false
        currentTime = 0.0
        command("stop()")
    }

    /** Moves to [seconds], clamped to the video. */
    public fun seekTo(seconds: Double) {
        val target = seconds.coerceAtLeast(0.0).let { if (duration > 0) it.coerceAtMost(duration) else it }
        currentTime = target
        command("seek(${jsNumber(target)})")
    }

    // Surface side --------------------------------------------------------------------------

    /** A surface shows this state; [run] evaluates a script in its page. */
    internal fun attach(run: (script: String, callback: ((String) -> Unit)?) -> Unit) {
        page = run
    }

    /**
     * Evaluates [script] in the player page and hands its result to [callback] (the engine's
     * encoding). False when no surface shows this state.
     */
    internal fun evaluate(
        script: String,
        callback: (String) -> Unit,
    ): Boolean {
        val run = page ?: return false
        run(script, callback)
        return true
    }

    /** The surface (or its page) is gone: commands wait for the next [onPageMessage] "ready". */
    internal fun detach() {
        page = null
        onPageReset()
    }

    /** The page is being replaced: commands wait for the new player's "ready". */
    internal fun onPageReset() {
        isReady = false
    }

    /** A message the player page posted (see [youTubePlayerHtml]). */
    internal fun onPageMessage(json: String) {
        val message = runCatching { Json.parseToJsonElement(json).jsonObject }.getOrNull() ?: return
        when (message.string("type")) {
            "ready" -> onReady()
            "state" -> onState(YouTubePlaybackState.fromCode(message.int("s") ?: -1))
            "progress" -> {
                message.double("t")?.let { currentTime = it }
                message.double("d")?.takeIf { it > 0 }?.let { duration = it }
                message.double("b")?.let { bufferedFraction = it.toFloat().coerceIn(0f, 1f) }
            }
            "rate" -> message.double("r")?.let { speedState = it.toFloat() }
            "error" -> {
                error = YouTubePlayerError.fromCode(message.int("c") ?: 0)
                wantsPlay = false
            }
        }
    }

    private fun onReady() {
        isReady = true
        command("volume(${(volumeState * MAX_YT_VOLUME).roundToInt()})")
        command("mute($mutedState)")
        command("rate(${jsNumber(speedState.toDouble())})")
        if (videoId != null && error == null) command(loadScript())
    }

    private fun onState(state: YouTubePlaybackState) {
        playbackState = state
        when (state) {
            YouTubePlaybackState.PLAYING -> wantsPlay = true
            YouTubePlaybackState.PAUSED -> wantsPlay = false
            YouTubePlaybackState.ENDED ->
                if (loop) {
                    command("seek(0)")
                    command("play()")
                } else {
                    wantsPlay = false
                    if (duration > 0) currentTime = duration
                    onPlaybackEnded?.invoke()
                }
            else -> Unit
        }
    }

    private fun loadScript(): String {
        val id = JsonPrimitive(videoId ?: return "")
        return "load($id, ${jsNumber(currentTime)}, $wantsPlay)"
    }

    /** Sends [call] (a `window.nucleusYouTube` method) to the player, dropped while it is not up. */
    private fun command(call: String) {
        if (call.isEmpty() || !isReady) return
        page?.invoke("window.nucleusYouTube && window.nucleusYouTube.$call;", null)
    }

    /** Playback speed bounds. */
    public companion object {
        /** Slowest [playbackSpeed]. */
        public const val MIN_PLAYBACK_SPEED: Float = 0.25f

        /** Fastest [playbackSpeed]. */
        public const val MAX_PLAYBACK_SPEED: Float = 2f

        private const val MAX_YT_VOLUME = 100
    }
}

/** Remembers a [YouTubePlayerState] whose first video is [videoId]; the arguments of the first composition are kept. */
@Composable
public fun rememberYouTubePlayerState(
    videoId: String? = null,
    startSeconds: Double = 0.0,
    autoplay: Boolean = false,
): YouTubePlayerState = remember { YouTubePlayerState(videoId, startSeconds, autoplay) }

/** [value] as a JS number literal (finite, never NaN). */
private fun jsNumber(value: Double): String = if (value.isFinite()) value.toString() else "0"

private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.int(key: String): Int? = (get(key) as? JsonPrimitive)?.intOrNull

private fun JsonObject.double(key: String): Double? =
    (get(key) as? JsonPrimitive)?.doubleOrNull?.takeIf {
        it.isFinite()
    }
