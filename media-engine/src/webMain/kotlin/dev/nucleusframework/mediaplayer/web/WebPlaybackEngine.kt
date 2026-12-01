package dev.nucleusframework.mediaplayer.web

import dev.nucleusframework.mediaplayer.engine.MediaInfo
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener
import kotlinx.browser.document
import kotlinx.browser.window
import org.w3c.dom.HTMLVideoElement
import org.w3c.dom.events.Event

/** Web: one HTML `<video>` element per session; `VideoPlayerSurface` hosts it behind the canvas. */
internal object WebPlaybackEngine : PlaybackEngine {
    override fun open(
        uri: String,
        listener: SessionListener,
    ): PlaybackSession = WebPlaybackSession(uri, listener)
}

internal class WebPlaybackSession(
    uri: String,
    private val listener: SessionListener,
) : PlaybackSession {
    override val videoOutput: HTMLVideoElement =
        (document.createElement("video") as HTMLVideoElement).apply {
            controls = false
            autoplay = false
            loop = false // setLooping turns the element's own loop on
            preload = "auto"
            setAttribute("playsinline", "")
            setAttribute("webkit-playsinline", "")
            style.width = "100%"
            style.height = "100%"
            style.backgroundColor = "black"
            style.display = "block"
            style.setProperty("pointer-events", "none")
        }

    private var released = false

    /** The hls.js instance playing an HLS source through MSE, or null (native playback). */
    private var hls: JsAny? = null
    private var presentedMs = -1L
    private var ownSeeks = 0
    private var ready = false
    private var buffering = false
    private var commandedPlaying = false
    private val listeners = mutableListOf<Pair<String, (Event) -> Unit>>()

    init {
        on("loadeddata") { reportReady() }
        on("canplay") {
            reportReady()
            setBuffering(false)
        }
        on("waiting") { if (ready) setBuffering(true) }
        on("playing") { setBuffering(false) }
        on("seeked") {
            if (!ready) return@on
            if (ownSeeks > 0) {
                ownSeeks--
                listener.onSeekCompleted((videoOutput.currentTime * MILLIS).toLong())
            } else if (videoOutput.loop) {
                // The element's own loop seeks back to 0: report the wrap, not a seek.
                listener.onLooped()
            }
        }
        on("ended") { if (ready) listener.onEnded() }
        on("resize") {
            if (ready &&
                videoOutput.videoWidth > 0
            ) {
                listener.onVideoSize(videoOutput.videoWidth, videoOutput.videoHeight)
            }
        }
        on("pause") {
            // Ours set commandedPlaying first; the end of the media is reported as "ended".
            if (ready && commandedPlaying && !videoOutput.ended) {
                commandedPlaying = false
                listener.onPausedByEngine()
            }
        }
        on("error") {
            when (videoOutput.error?.code?.toInt()) {
                MEDIA_ERR_NETWORK -> listener.onError(SessionErrorKind.Network, "MediaError 2 (network)")
                MEDIA_ERR_DECODE -> listener.onError(SessionErrorKind.Codec, "MediaError 3 (decode)")
                // The spec folds every failure before the metadata into this code: a refused
                // connection, an HTTP error and an unknown container all read the same. A HEAD
                // fetch tells them apart: rejected means the network, answered means the source.
                MEDIA_ERR_SRC_NOT_SUPPORTED ->
                    probeReachable(uri) { reachable ->
                        if (!released) {
                            if (reachable) {
                                listener.onError(SessionErrorKind.Source, "MediaError 4 (source not supported)")
                            } else {
                                listener.onError(SessionErrorKind.Network, "MediaError 4: the server cannot be reached")
                            }
                        }
                    }
                else -> listener.onError(SessionErrorKind.Unknown, "MediaError ${videoOutput.error?.code}")
            }
        }
        // The frame the browser presents, for the paused position (PlaybackSession.displayedFrameMs).
        watchPresentedFrames(videoOutput) { mediaTime ->
            if (!released) {
                presentedMs =
                    kotlin.math.ceil(mediaTime * MILLIS).toLong()
            }
        }
        if (isHls(uri)) {
            // hls.js where the browser has MSE, the same in every browser; native HLS otherwise.
            loadHls(
                videoOutput,
                uri,
                onAttached = { instance ->
                    if (released) {
                        instance?.let(::destroyHls)
                    } else if (instance != null) {
                        hls = instance
                    } else {
                        attachNatively(uri)
                    }
                },
                onFatal = { kind, status, details ->
                    if (!released) {
                        listener.onError(
                            hlsErrorKind(kind),
                            "HLS $details${if (status > 0) " (HTTP $status)" else ""}",
                        )
                    }
                },
            )
        } else {
            attachNatively(uri)
        }
    }

    private fun attachNatively(uri: String) {
        videoOutput.src = uri
        videoOutput.load()
    }

    private fun on(
        type: String,
        handler: (Event) -> Unit,
    ) {
        val guarded: (Event) -> Unit = { if (!released) handler(it) }
        listeners += type to guarded
        videoOutput.addEventListener(type, guarded)
    }

    private fun reportReady() {
        if (ready) return
        ready = true
        val duration = videoOutput.duration
        val w = videoOutput.videoWidth
        val h = videoOutput.videoHeight
        listener.onReady(
            MediaInfo(
                // NaN while unknown, Infinity for live streams.
                durationMs = if (duration.isFinite() && duration > 0) (duration * 1000).toLong() else 0L,
                width = w,
                height = h,
                hasVideo = w > 0 && h > 0,
            ),
        )
    }

    private fun setBuffering(value: Boolean) {
        if (!ready || buffering == value) return
        buffering = value
        listener.onBuffering(value)
    }

    override fun play() {
        if (released) return
        commandedPlaying = true
        videoOutput.play()
        // A rejected play() (autoplay policy) fires no event: look at the element afterwards.
        window.setTimeout({
            if (!released && commandedPlaying && videoOutput.paused && !videoOutput.ended) {
                commandedPlaying = false
                listener.onPausedByEngine()
            }
            null
        }, AUTOPLAY_CHECK_MS)
    }

    override fun pause() {
        if (released) return
        commandedPlaying = false
        videoOutput.pause()
    }

    override fun seekTo(positionMs: Long) {
        if (released) return
        ownSeeks++
        videoOutput.currentTime = positionMs / MILLIS
    }

    override val loopsNatively: Boolean get() = true

    override fun setLooping(looping: Boolean) {
        if (!released) videoOutput.loop = looping
    }

    override fun setVolume(volume: Float) {
        if (!released) videoOutput.volume = volume.toDouble()
    }

    override fun setRate(rate: Float) {
        if (released) return
        videoOutput.defaultPlaybackRate = rate.toDouble()
        videoOutput.playbackRate = rate.toDouble()
    }

    override val positionMs: Long get() = if (released) 0L else (videoOutput.currentTime * MILLIS).toLong()

    override val displayedFrameMs: Long? get() = presentedMs.takeIf { it >= 0 }

    override fun release() {
        if (released) return
        released = true
        listeners.forEach { (type, l) -> videoOutput.removeEventListener(type, l) }
        listeners.clear()
        videoOutput.pause()
        hls?.let(::destroyHls)
        hls = null
        // Detaching the source is what makes the browser drop the connection and the decoder.
        videoOutput.removeAttribute("src")
        videoOutput.load()
        videoOutput.remove()
    }

    private companion object {
        const val MEDIA_ERR_NETWORK = 2
        const val MEDIA_ERR_DECODE = 3
        const val MEDIA_ERR_SRC_NOT_SUPPORTED = 4
        const val AUTOPLAY_CHECK_MS = 300
        const val MILLIS = 1000.0
    }
}

/** An HLS playlist: `.m3u8` at the end of the path, whatever the query or fragment. */
private fun isHls(uri: String): Boolean =
    uri.substringBefore('#').substringBefore('?').endsWith(".m3u8", ignoreCase = true)

private const val HLS_SOURCE = 1
private const val HLS_NETWORK = 2
private const val HLS_CODEC = 3

private fun hlsErrorKind(kind: Int): SessionErrorKind =
    when (kind) {
        HLS_SOURCE -> SessionErrorKind.Source
        HLS_NETWORK -> SessionErrorKind.Network
        HLS_CODEC -> SessionErrorKind.Codec
        else -> SessionErrorKind.Unknown
    }

/**
 * Loads hls.js (on first use) and plays [url] in [video] through it, handing the instance to
 * [onAttached]; null when the browser has no MSE or hls.js cannot load (play natively then).
 * A fatal error, or any HTTP 4xx answer, goes to [onFatal]: an HTTP error status means the
 * source (1), no answer the network (2), a media error the codec (3), anything else unknown (4).
 */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun loadHls(
    video: HTMLVideoElement,
    url: String,
    onAttached: (JsAny?) -> Unit,
    onFatal: (Int, Int, String) -> Unit,
): Unit =
    js(
        """import('hls.js').then(function (m) {
            var Hls = m.default || m;
            if (!Hls.isSupported()) { onAttached(null); return; }
            // A live playlist has no end: its duration is Infinity, as for a native live stream.
            var hls = new Hls({ liveDurationInfinity: true });
            hls.on(Hls.Events.ERROR, function (event, data) {
                var status = data.response && typeof data.response.code === 'number' ? data.response.code : 0;
                // An HTTP 4xx is final, as on every other engine: hls.js would retry a missing
                // segment for minutes, switching to the same variant again and again.
                var refused = data.type === Hls.ErrorTypes.NETWORK_ERROR && status >= 400 && status < 500;
                if (!data.fatal && !refused) return;
                var kind = data.type === Hls.ErrorTypes.MEDIA_ERROR ? 3
                    : status >= 400 ? 1
                    : data.type === Hls.ErrorTypes.NETWORK_ERROR ? 2 : 4;
                hls.destroy();
                onFatal(kind, status, String(data.details));
            });
            hls.loadSource(url);
            hls.attachMedia(video);
            onAttached(hls);
        }, function () { onAttached(null); })""",
    )

@Suppress("UnusedParameter") // read by the JavaScript body
private fun destroyHls(hls: JsAny): Unit = js("hls.destroy()")

/** Calls [onResult] with whether [url]'s server answers at all (any status, CORS or not). */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun probeReachable(
    url: String,
    onResult: (Boolean) -> Unit,
): Unit =
    js(
        """fetch(url, { method: 'HEAD', mode: 'no-cors', cache: 'no-store' })
            .then(function () { onResult(true); }, function () { onResult(false); })""",
    )

/**
 * Calls [onFrame] with the media time of every frame [video] presents, through
 * `requestVideoFrameCallback` where the browser has it (Chromium, Safari, Firefox 132+).
 */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun watchPresentedFrames(
    video: HTMLVideoElement,
    onFrame: (Double) -> Unit,
): Unit =
    js(
        """(function () {
            if (!video.requestVideoFrameCallback) return;
            var loop = function (now, meta) { onFrame(meta.mediaTime); video.requestVideoFrameCallback(loop); };
            video.requestVideoFrameCallback(loop);
        })()""",
    )
