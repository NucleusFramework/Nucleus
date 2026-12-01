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
