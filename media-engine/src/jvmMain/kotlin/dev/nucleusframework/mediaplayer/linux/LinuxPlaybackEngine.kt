package dev.nucleusframework.mediaplayer.linux

import dev.nucleusframework.mediaplayer.AdaptiveFormat
import dev.nucleusframework.mediaplayer.EqualizerBand
import dev.nucleusframework.mediaplayer.MediaDownloads
import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.PlaybackStats
import dev.nucleusframework.mediaplayer.SeekMode
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.desktop.DataSourceServer
import dev.nucleusframework.mediaplayer.desktop.DesktopVideoSink
import dev.nucleusframework.mediaplayer.desktop.FailedSession
import dev.nucleusframework.mediaplayer.desktop.HeaderProxy
import dev.nucleusframework.mediaplayer.desktop.NativePlaybackSession
import dev.nucleusframework.mediaplayer.desktop.NativeVideoTexture
import dev.nucleusframework.mediaplayer.desktop.toEngineUri
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.Executors

private const val CONNECT_TIMEOUT_S = 5L
private const val REQUEST_TIMEOUT_S = 10L
private const val HTTP_OK_FIRST = 200
private const val HTTP_OK_LAST = 299

/** Linux: GStreamer's playbin3, each frame drawn by the GPU into a DMA-BUF that `TextureView` imports. */
internal class LinuxPlaybackEngine(
    private val videoSink: (() -> DesktopVideoSink)?,
) : PlaybackEngine {
    override fun open(
        item: MediaItem,
        listener: SessionListener,
    ): PlaybackSession {
        if (!LinuxMediaBridge.isLoaded) {
            return FailedSession.also {
                listener.onError(SessionErrorKind.Unknown, "nucleus_mediaplayer is not available (GStreamer 1.20+)")
            }
        }
        val engineUri =
            toEngineUri(
                DataSourceServer.uriFor(item.uri)
                    ?: MediaDownloads.storedUri(item.uri)
                    ?: HeaderProxy.uriFor(item.uri, item.headers),
            )
        val session = LinuxMediaBridge.register { id -> LinuxPlaybackSession(id, listener, videoSink, engineUri) }
        // An audio player: no video branch, the picture never decoded.
        LinuxMediaBridge.nOpen(session.id, engineUri, videoSink == null)
        AdaptiveVariants.read(
            engineUri,
            item.format,
            video = videoSink != null,
        ) { manifest -> session.setManifest(manifest) }
        return session
    }
}

internal class LinuxPlaybackSession(
    id: Long,
    listener: SessionListener,
    videoSink: (() -> DesktopVideoSink)?,
    private val source: String,
) : NativePlaybackSession(id, listener, videoSink, LinuxMediaBridge::nBufferedRanges) {
    private var closestSync = false

    // Read once, on the first key-frame seek mode (player's serialized context, as every call).
    private val keyFrames: LongArray? by lazy { Mp4KeyFrames.of(source)?.takeIf { it.isNotEmpty() } }

    override fun play() = LinuxMediaBridge.nPlay(id)

    override fun pause() = LinuxMediaBridge.nPause(id)

    override fun seekTo(positionMs: Long) {
        val keys = if (closestSync) keyFrames else null
        LinuxMediaBridge.nSeek(id, if (keys != null) Mp4KeyFrames.nearest(keys, positionMs) else positionMs)
    }

    override fun setSeekMode(mode: SeekMode) {
        closestSync = mode == SeekMode.CLOSEST_SYNC
        // An MP4 file's key frames are known here and seeked to exactly; elsewhere GStreamer's
        // key-unit seek finds one.
        LinuxMediaBridge.nSetSeekMode(id, closestSync && keyFrames == null)
    }

    override val seeksToKeyFrames: Boolean get() = true

    override fun setVolume(volume: Float) = LinuxMediaBridge.nSetVolume(id, volume)

    override fun setRate(rate: Float) = LinuxMediaBridge.nSetRate(id, rate)

    override fun setPreservesPitch(preserves: Boolean) = LinuxMediaBridge.nSetPreservesPitch(id, preserves)

    override fun setAudioEffects(
        loudnessGainDb: Float,
        bands: List<EqualizerBand>,
    ) = LinuxMediaBridge.nSetAudioEffects(
        id,
        loudnessGainDb,
        FloatArray(bands.size) { bands[it].frequencyHz },
        FloatArray(bands.size) { bands[it].gainDb },
    )

    override val outputLevelDb: Float?
        get() = LinuxMediaBridge.nOutputLevel(id).takeUnless { it.isNaN() }

    override val loopsNatively: Boolean get() = true

    override fun setLooping(looping: Boolean) = LinuxMediaBridge.nSetLooping(id, looping)

    override fun selectTrack(id: String) = LinuxMediaBridge.nSelectTrack(this.id, id)

    override fun clearTrackSelection(type: TrackType) =
        LinuxMediaBridge.nClearTrackSelection(
            id,
            when (type) {
                TrackType.AUDIO -> 0
                TrackType.VIDEO -> 1
                TrackType.TEXT -> 2
            },
        )

    override val positionMs: Long get() = LinuxMediaBridge.nPosition(id)

    override val seekableMs: LongRange?
        get() {
            val start = LinuxMediaBridge.nSeekableStart(id)
            val end = LinuxMediaBridge.nSeekableEnd(id)
            return if (start >= 0 && end > start) start..end else null
        }

    override val stats: PlaybackStats
        get() {
            val s = LinuxMediaBridge.nStats(id) ?: return PlaybackStats()
            return PlaybackStats(renderedFrames = s[0], droppedFrames = s[1], bufferedAheadMs = s[2])
        }

    override val displayedFrameMs: Long? get() = LinuxMediaBridge.nDisplayedFrame(id).takeIf { it >= 0 }

    fun setManifest(manifest: AdaptiveVariants.Manifest) {
        if (released) return
        val variants = manifest.variants
        if (variants.size > 1) {
            LinuxMediaBridge.nSetVariants(
                id,
                IntArray(variants.size) { variants[it].width },
                IntArray(variants.size) { variants[it].height },
                LongArray(variants.size) { variants[it].bitrate },
            )
        }
        for (e in manifest.events) {
            LinuxMediaBridge.nAddTimedMetadata(id, e.scheme, e.value, e.id, e.data, e.startMs, e.durationMs)
        }
    }

    override fun releaseNative() {
        // The composition lets go of the DMA-BUF before the native side closes its descriptor.
        videoOutput?.onTexture(null)
        // Synchronous: the pipeline is stopped and its bus thread joined; nothing is reported after.
        LinuxMediaBridge.nRelease(id)
        LinuxMediaBridge.unregister(id)
    }

    @Suppress("LongParameterList")
    fun onTexture(
        fd: Int,
        width: Int,
        height: Int,
        stride: Int,
        fourcc: Int,
        offset: Int,
        modifier: Long,
    ) = publishTexture(NativeVideoTexture.DmaBuf(fd, width, height, stride, fourcc, offset, modifier))
}

/**
 * What GStreamer's adaptive demuxers use but do not expose, read from the manifest once more: the
 * video variants (an HLS master playlist's `EXT-X-STREAM-INF`, a DASH manifest's video
 * `Representation`s; a variant is chosen by pinning the demuxer's bitrate range to it) and a DASH
 * manifest's `EventStream` events (timed metadata).
 */
internal object AdaptiveVariants {
    data class Variant(
        val width: Int,
        val height: Int,
        val bitrate: Long,
    )

    data class Event(
        val scheme: String,
        val value: String,
        val id: String?,
        val data: String,
        val startMs: Long,
        val durationMs: Long,
    )

    class Manifest(
        val variants: List<Variant>,
        val events: List<Event>,
    )

    private val executor =
        Executors.newSingleThreadExecutor { r -> Thread(r, "nucleus-media-variants").apply { isDaemon = true } }
    private val client: HttpClient by lazy {
        HttpClient
            .newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_S))
            .build()
    }

    fun read(
        uri: String,
        format: AdaptiveFormat?,
        video: Boolean,
        onManifest: (Manifest) -> Unit,
    ) {
        val path = uri.substringBefore('?').substringBefore('#').lowercase()
        val hls =
            when {
                format != null -> format == AdaptiveFormat.HLS
                path.endsWith(".m3u8") -> true
                path.endsWith(".mpd") -> false
                else -> return
            }
        executor.execute {
            val text = runCatching { fetch(uri) }.getOrNull() ?: return@execute
            val variants =
                when {
                    !video -> emptyList()
                    hls -> parseHls(text)
                    else -> parseDash(text)
                }
            val events = if (hls) emptyList() else parseDashEvents(text)
            if (variants.size > 1 || events.isNotEmpty()) onManifest(Manifest(variants, events))
        }
    }

    private fun fetch(uri: String): String? =
        if (uri.startsWith("/")) {
            File(uri).readText()
        } else if (uri.startsWith("file:")) {
            File(URI(uri)).readText()
        } else {
            val response =
                client.send(
                    HttpRequest
                        .newBuilder(URI(uri))
                        .timeout(Duration.ofSeconds(REQUEST_TIMEOUT_S))
                        .GET()
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )
            response.body().takeIf { response.statusCode() in HTTP_OK_FIRST..HTTP_OK_LAST }
        }

    private val ATTRIBUTE = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""")

    fun parseHls(text: String): List<Variant> =
        text
            .lineSequence()
            .filter { it.startsWith("#EXT-X-STREAM-INF:") }
            .mapNotNull { line ->
                val attributes =
                    ATTRIBUTE
                        .findAll(line.substringAfter(':'))
                        .associate { it.groupValues[1] to it.groupValues[2].trim('"') }
                val resolution = attributes["RESOLUTION"]?.split('x') ?: return@mapNotNull null
                Variant(
                    width = resolution.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null,
                    height = resolution.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null,
                    bitrate = attributes["BANDWIDTH"]?.toLongOrNull() ?: 0L,
                )
            }.distinct()
            .toList()

    private val EVENT_STREAM = Regex("""<EventStream\b([^>]*)>(.*?)</EventStream>""", RegexOption.DOT_MATCHES_ALL)
    private val EVENT = Regex("""<Event\b([^>]*?)(?:/>|>(.*?)</Event>)""", RegexOption.DOT_MATCHES_ALL)

    /** The manifest's `EventStream` events (period-relative times, the period starting at 0). */
    fun parseDashEvents(text: String): List<Event> =
        EVENT_STREAM
            .findAll(text)
            .flatMap { stream ->
                val attributes = attributesOf(stream.groupValues[1])
                val scheme = attributes["schemeIdUri"].orEmpty()
                val value = attributes["value"].orEmpty()
                val timescale = attributes["timescale"]?.toLongOrNull()?.takeIf { it > 0 } ?: 1L
                EVENT.findAll(stream.groupValues[2]).map { event ->
                    val e = attributesOf(event.groupValues[1])
                    Event(
                        scheme = scheme,
                        value = value,
                        id = e["id"],
                        data = unescape(event.groupValues[2].trim()),
                        startMs = (e["presentationTime"]?.toLongOrNull() ?: 0L) * 1000 / timescale,
                        durationMs = (e["duration"]?.toLongOrNull() ?: 0L) * 1000 / timescale,
                    )
                }
            }.toList()

    private fun attributesOf(text: String): Map<String, String> =
        XML_ATTRIBUTE.findAll(text).associate { it.groupValues[1] to unescape(it.groupValues[2]) }

    private fun unescape(text: String): String =
        text
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")

    private val REPRESENTATION = Regex("""<Representation\b([^>]*)>""")
    private val XML_ATTRIBUTE = Regex("""(\w+)="([^"]*)"""")

    fun parseDash(text: String): List<Variant> =
        REPRESENTATION
            .findAll(text)
            .mapNotNull { match ->
                val attributes =
                    XML_ATTRIBUTE.findAll(match.groupValues[1]).associate {
                        it.groupValues[1] to
                            it.groupValues[2]
                    }
                Variant(
                    width = attributes["width"]?.toIntOrNull() ?: return@mapNotNull null,
                    height = attributes["height"]?.toIntOrNull() ?: return@mapNotNull null,
                    bitrate = attributes["bandwidth"]?.toLongOrNull() ?: 0L,
                )
            }.distinct()
            .toList()
}
