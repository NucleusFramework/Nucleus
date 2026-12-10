package dev.nucleusframework.mediaplayer.web

import dev.nucleusframework.mediaplayer.AdaptiveFormat
import dev.nucleusframework.mediaplayer.BufferedRange
import dev.nucleusframework.mediaplayer.EqualizerBand
import dev.nucleusframework.mediaplayer.MediaChapter
import dev.nucleusframework.mediaplayer.MediaDataSources
import dev.nucleusframework.mediaplayer.MediaDownloads
import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.MediaTrack
import dev.nucleusframework.mediaplayer.PlaybackStats
import dev.nucleusframework.mediaplayer.SeekMode
import dev.nucleusframework.mediaplayer.TimedMetadata
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.VideoFrame
import dev.nucleusframework.mediaplayer.VideoPlayerError
import dev.nucleusframework.mediaplayer.engine.MediaInfo
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener
import dev.nucleusframework.mediaplayer.isStored
import dev.nucleusframework.mediaplayer.revokeObjectUrl
import dev.nucleusframework.mediaplayer.subtitle.SubtitleCue
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.w3c.dom.HTMLSourceElement
import org.w3c.dom.HTMLVideoElement
import org.w3c.dom.events.Event
import kotlin.js.JsAny

/**
 * Web: one HTML `<video>` element per session, never added to the page: `VideoPlayerSurface`
 * copies its frames into a WebGL texture that Compose draws (`media-player`).
 */
internal class WebPlaybackEngine private constructor(
    private val audioOnly: Boolean,
) : PlaybackEngine {
    override fun open(
        item: MediaItem,
        listener: SessionListener,
    ): PlaybackSession = WebPlaybackSession(item, listener, audioOnly)

    companion object {
        /** A `<video>` element: the picture and the sound. */
        val Video: WebPlaybackEngine = WebPlaybackEngine(audioOnly = false)

        /** An `<audio>` element: the sound of any media, its picture never decoded. */
        val AudioOnly: WebPlaybackEngine = WebPlaybackEngine(audioOnly = true)
    }
}

internal class WebPlaybackSession(
    item: MediaItem,
    private val listener: SessionListener,
    private val audioOnly: Boolean = false,
) : PlaybackSession {
    private val format = item.format
    private val storedScope = CoroutineScope(Dispatchers.Default)

    // The object URLs of a stored media's copy, revoked with the session.
    private val objectUrls = mutableListOf<String>()

    // An audio player's element is an <audio>: it plays a video file's sound without decoding
    // its picture. Only the members both share are used on it (videoWidth reads 0 through
    // [pictureWidth] / [pictureHeight]).
    override val videoOutput: HTMLVideoElement =
        document.createElement(if (audioOnly) "audio" else "video").unsafeCast<HTMLVideoElement>().apply {
            controls = false
            autoplay = false
            loop = false // setLooping turns the element's own loop on
            preload = "auto"
            setAttribute("playsinline", "")
            setAttribute("webkit-playsinline", "")
        }

    private var released = false

    /** The streaming player's stream (HLS, DASH through MSE), or null (native playback). */
    private var stream: WebStream? = null
    private var nativeSource: HTMLSourceElement? = null
    private var ownSeeks = 0
    private var ready = false

    // The video codec the streaming player could not run, the element trying it anyway.
    private var unplayableVideoCodec: String? = null
    private var codecFailed = false
    private var buffering = false
    private var commandedPlaying = false
    private val listeners = mutableListOf<Pair<String, (Event) -> Unit>>()

    init {
        val uri = item.uri
        val headers = item.headers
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
            if (ready && pictureWidth > 0) listener.onVideoSize(pictureWidth, pictureHeight)
        }
        on("pause") {
            // Ours set commandedPlaying first; the end of the media is reported as "ended".
            if (ready && commandedPlaying && !videoOutput.ended) {
                commandedPlaying = false
                listener.onPausedByEngine()
            }
        }
        on("error") {
            val code = videoOutput.error?.code?.toInt()
            val codec = unplayableVideoCodec
            if (codec != null && (code == MEDIA_ERR_DECODE || code == MEDIA_ERR_SRC_NOT_SUPPORTED)) {
                return@on failCodec(codec)
            }
            when (code) {
                MEDIA_ERR_NETWORK -> listener.onError(SessionErrorKind.Network, "MediaError 2 (network)")
                MEDIA_ERR_DECODE ->
                    listener.onError(
                        SessionErrorKind.Codec,
                        "MediaError 3 (decode)" +
                            mediaErrorMessage(videoOutput).let { if (it.isEmpty()) "" else ": $it" },
                    )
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
        if (MediaDownloads.isStored(uri)) {
            // A stored media plays from object URLs of its stored copy, network or not.
            storedScope.launch {
                val url = MediaDownloads.storedSource(uri) { objectUrls += it }
                when {
                    released -> Unit
                    url != null -> attachSource(url, uri, emptyMap())
                    else -> attachSource(uri, uri, headers)
                }
                if (released) releaseObjectUrls()
            }
        } else {
            attachSource(uri, uri, headers)
        }
    }

    private fun releaseObjectUrls() {
        objectUrls.forEach(::revokeObjectUrl)
        objectUrls.clear()
    }

    /**
     * Plays [source]: through the streaming module of [formatUri]'s format when there is one (a
     * stored stream's object URL has no extension: [formatUri] is the URI it was stored from), with
     * [headers] fetched first for a plain file, or natively.
     */
    private fun attachSource(
        source: String,
        formatUri: String,
        headers: Map<String, String>,
    ) {
        val streaming = WebStreaming.playerFor(formatUri, format)
        if (streaming != null) {
            // A format played through MSE by its own module (media-hls, ...), the same in every
            // browser; the element itself only when the browser cannot run it.
            stream =
                streaming.attach(
                    videoOutput,
                    source,
                    headers,
                    object : WebStreamEvents {
                        override fun onUnsupported() {
                            if (!released) attachNativelyOrData(source)
                        }

                        override fun onVideoCodecUnsupported(codec: String) {
                            unplayableVideoCodec = codec
                            onUnsupported()
                        }

                        override fun onError(error: VideoPlayerError) {
                            if (!released) listener.onError(error.kind, error.text)
                        }

                        override fun onTracks(tracks: List<MediaTrack>) {
                            if (!released) listener.onTracks(tracks)
                        }

                        override fun onCues(cues: List<String>) {
                            if (!released) listener.onCues(cues)
                        }

                        override fun onStyledCues(cues: List<SubtitleCue>) {
                            if (!released) listener.onStyledCues(cues)
                        }

                        override fun onTimedMetadata(metadata: TimedMetadata) {
                            if (!released) listener.onTimedMetadata(metadata)
                        }

                        override fun onChapters(chapters: List<MediaChapter>) {
                            if (!released) listener.onChapters(chapters)
                        }
                    },
                )
        } else if (headers.isNotEmpty()) {
            // An element sends no headers of ours: the file is fetched with them, then played.
            fetchWithHeaders(
                source,
                headers.entries.joinToString("\n") { "${it.key}\t${it.value}" },
            ) { blobUrl, status ->
                when {
                    released -> blobUrl?.let(::revokeBlobUrl)
                    blobUrl != null -> {
                        this.blobUrl = blobUrl
                        attachNatively(blobUrl)
                    }
                    status > 0 -> listener.onError(SessionErrorKind.Source, "HTTP $status")
                    else -> listener.onError(SessionErrorKind.Network, "the server cannot be reached")
                }
            }
        } else {
            attachNativelyOrData(source)
        }
    }

    /** The object URL of a file fetched with headers, revoked with the session. */
    private var blobUrl: String? = null

    /**
     * [uri] given to the element, except an app's `nucleus-data://` source, which the element
     * cannot fetch: read whole into a blob first (only the MSE path reads one by range).
     */
    private fun attachNativelyOrData(uri: String) {
        val data = MediaDataSources.lookup(uri) ?: return attachNatively(uri)
        storedScope.launch {
            val url =
                try {
                    blobUrlOf(readWhole(data))
                } catch (
                    // The app's source may throw anything.
                    @Suppress("TooGenericExceptionCaught") e: Exception,
                ) {
                    if (!released) listener.onError(SessionErrorKind.Source, "Data source failed: ${e.message}")
                    return@launch
                }
            if (released) {
                revokeBlobUrl(url)
            } else {
                blobUrl = url
                attachNatively(url)
            }
        }
    }

    private fun attachNatively(uri: String) {
        if (format == null) {
            videoOutput.src = uri
        } else {
            val source = document.createElement("source").unsafeCast<HTMLSourceElement>()
            source.type =
                when (format) {
                    AdaptiveFormat.HLS -> "application/vnd.apple.mpegurl"
                    AdaptiveFormat.DASH -> "application/dash+xml"
                }
            source.src = uri
            source.addEventListener("error", {
                if (!released) listener.onError(SessionErrorKind.Source, "Cannot play $format")
            })
            nativeSource = source
            videoOutput.appendChild(source)
        }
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
        if (ready || codecFailed) return
        unplayableVideoCodec?.let { codec ->
            // The element played what it could of a video codec it cannot decode: the sound only.
            if (videoOutput.videoWidth == 0) return failCodec(codec)
        }
        ready = true
        val duration = videoOutput.duration
        val w = pictureWidth
        val h = pictureHeight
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

    private fun failCodec(codec: String) {
        if (codecFailed) return
        codecFailed = true
        videoOutput.pause()
        listener.onCodecError("No $codec decoder in this browser", codec, emptyList())
    }

    private val pictureWidth: Int get() = if (audioOnly) 0 else videoOutput.videoWidth

    private val pictureHeight: Int get() = if (audioOnly) 0 else videoOutput.videoHeight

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
        if (fastSeeks) fastSeek(videoOutput, positionMs / MILLIS) else videoOutput.currentTime = positionMs / MILLIS
    }

    private var fastSeeks = false

    // HTMLMediaElement.fastSeek: Firefox and Safari. Chrome has none and seeks exactly.
    override val seeksToKeyFrames: Boolean get() = hasFastSeek(videoOutput)

    override fun setSeekMode(mode: SeekMode) {
        fastSeeks = mode == SeekMode.CLOSEST_SYNC && hasFastSeek(videoOutput)
    }

    // The element's WebAudio graph (filters, gain, analyser), made on the first effect asked for:
    // routing an element through WebAudio silences media from another origin without CORS.
    private var audioGraph: JsAny? = null

    override fun setAudioEffects(
        loudnessGainDb: Float,
        bands: List<EqualizerBand>,
    ) {
        if (released || (audioGraph == null && loudnessGainDb == 0f && bands.isEmpty())) return
        val graph = audioGraph ?: createAudioGraph(videoOutput)?.also { audioGraph = it } ?: return
        setGraphEffects(graph, loudnessGainDb.toDouble(), bands.joinToString(";") { "${it.frequencyHz},${it.gainDb}" })
    }

    override val outputLevelDb: Float?
        get() = audioGraph?.let { graphLevelDb(it).toFloat() }

    override fun setPreservesPitch(preserves: Boolean) {
        if (!released) setPreservesPitch(videoOutput, preserves)
    }

    override fun selectTrack(id: String) {
        if (!released) stream?.selectTrack(id)
    }

    override fun clearTrackSelection(type: TrackType) {
        if (!released) stream?.clearTrackSelection(type)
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

    override val bufferedRanges: List<BufferedRange>
        get() {
            val ranges = videoOutput.buffered
            return List(ranges.length) { i -> BufferedRange(ranges.start(i), ranges.end(i)) }
        }

    // The element's own counts (getVideoPlaybackQuality; an <audio> has none) and buffered ranges.
    override val stats: PlaybackStats
        get() {
            if (released) return PlaybackStats()
            val total = if (audioOnly) 0.0 else totalVideoFrames(videoOutput)
            val dropped = if (audioOnly) 0.0 else droppedVideoFrames(videoOutput)
            // Bytes only where a player of ours fetches them (MSE); the element counts none it shows.
            return PlaybackStats(
                renderedFrames = (total - dropped).toLong().coerceAtLeast(0),
                droppedFrames = dropped.toLong(),
                bufferedAheadMs = (bufferedAhead(videoOutput) * MILLIS).toLong(),
                bytesReceived = stream?.bytesReceived ?: 0L,
                downloadBitsPerSecond = stream?.downloadBitsPerSecond ?: 0L,
            )
        }

    override val seekableMs: LongRange?
        get() {
            if (released) return null
            val start = seekableStart(videoOutput)
            val end = seekableEnd(videoOutput)
            return if (start >= 0 && end > start) (start * MILLIS).toLong()..(end * MILLIS).toLong() else null
        }

    /**
     * The element's current frame, drawn into a canvas at the video's size; null without a
     * picture, or when the media comes from another origin without CORS (the canvas is tainted).
     */
    override suspend fun captureFrame(): VideoFrame? {
        if (released || audioOnly) return null
        val w = videoOutput.videoWidth
        val h = videoOutput.videoHeight
        if (w <= 0 || h <= 0) return null
        val data = framePixels(videoOutput, w, h) ?: return null
        return VideoFrame(w, h, IntArray(w * h) { argbAt(data, it) })
    }

    // No displayedFrameMs: requestVideoFrameCallback never fires for an element outside the page.
    // Paused, the element's currentTime is the target of the last seek or where it stopped, inside
    // the frame it shows: the position names the same frame.

    override fun release() {
        if (released) return
        released = true
        listeners.forEach { (type, l) -> videoOutput.removeEventListener(type, l) }
        listeners.clear()
        videoOutput.pause()
        stream?.release()
        stream = null
        blobUrl?.let(::revokeBlobUrl)
        blobUrl = null
        releaseObjectUrls()
        // Detaching the source is what makes the browser drop the connection and the decoder.
        videoOutput.removeAttribute("src")
        nativeSource?.let { videoOutput.removeChild(it) }
        videoOutput.load()
    }

    private companion object {
        const val MEDIA_ERR_NETWORK = 2
        const val MEDIA_ERR_DECODE = 3
        const val MEDIA_ERR_SRC_NOT_SUPPORTED = 4
        const val AUTOPLAY_CHECK_MS = 300
        const val MILLIS = 1000.0
    }
}

private val VideoPlayerError.kind: SessionErrorKind
    get() =
        when (this) {
            is VideoPlayerError.SourceError -> SessionErrorKind.Source
            is VideoPlayerError.NetworkError -> SessionErrorKind.Network
            is VideoPlayerError.CodecError -> SessionErrorKind.Codec
            is VideoPlayerError.UnknownError -> SessionErrorKind.Unknown
        }

private val VideoPlayerError.text: String
    get() =
        when (this) {
            is VideoPlayerError.SourceError -> message
            is VideoPlayerError.NetworkError -> message
            is VideoPlayerError.CodecError -> message
            is VideoPlayerError.UnknownError -> message
        }

/**
 * Fetches [url] with [headers] (one "name<TAB>value" per line) and calls [onDone] with an object
 * URL of the whole body, or null and the HTTP status (0: no answer).
 */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun fetchWithHeaders(
    url: String,
    headers: String,
    onDone: (String?, Int) -> Unit,
): Unit =
    js(
        """(function () {
            var h = {};
            headers.split('\n').forEach(function (line) {
                var i = line.indexOf('\t');
                if (i > 0) h[line.substring(0, i)] = line.substring(i + 1);
            });
            fetch(url, { headers: h, cache: 'no-store' }).then(function (r) {
                if (!r.ok) { onDone(null, r.status); return; }
                return r.blob().then(function (b) { onDone(URL.createObjectURL(b), r.status); });
            }, function () { onDone(null, 0); });
        })()""",
    )

@Suppress("UnusedParameter") // read by the JavaScript body
private fun revokeBlobUrl(url: String): Unit = js("URL.revokeObjectURL(url)")

@Suppress("UnusedParameter") // read by the JavaScript body
private fun seekableStart(video: HTMLVideoElement): Double = js("video.seekable.length ? video.seekable.start(0) : -1")

@Suppress("UnusedParameter") // read by the JavaScript body
private fun seekableEnd(
    video: HTMLVideoElement,
): Double = js("video.seekable.length ? video.seekable.end(video.seekable.length - 1) : -1")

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

@Suppress("UnusedParameter") // read by the JavaScript body
private fun hasFastSeek(element: HTMLVideoElement): Boolean = js("typeof element.fastSeek === 'function'")

@Suppress("UnusedParameter") // read by the JavaScript body
private fun fastSeek(
    element: HTMLVideoElement,
    seconds: Double,
): Unit = js("element.fastSeek(seconds)")

@Suppress("UnusedParameter") // read by the JavaScript body
private fun totalVideoFrames(video: HTMLVideoElement): Double =
    js("video.getVideoPlaybackQuality ? video.getVideoPlaybackQuality().totalVideoFrames : 0")

@Suppress("UnusedParameter") // read by the JavaScript body
private fun droppedVideoFrames(video: HTMLVideoElement): Double =
    js("video.getVideoPlaybackQuality ? video.getVideoPlaybackQuality().droppedVideoFrames : 0")

/** Seconds buffered past the position, in the buffered range that holds it. */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun bufferedAhead(video: HTMLVideoElement): Double =
    js(
        """(function () {
            var t = video.currentTime, b = video.buffered;
            for (var i = 0; i < b.length; i++) if (b.start(i) <= t + 0.001 && t <= b.end(i)) return b.end(i) - t;
            return 0;
        })()""",
    )

@Suppress("UnusedParameter") // read by the JavaScript body
private fun setPreservesPitch(
    element: HTMLVideoElement,
    preserves: Boolean,
): Unit = js("element.preservesPitch = preserves")
