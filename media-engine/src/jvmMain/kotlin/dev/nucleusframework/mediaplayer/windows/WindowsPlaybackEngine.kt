package dev.nucleusframework.mediaplayer.windows

import dev.nucleusframework.mediaplayer.AdaptiveFormat
import dev.nucleusframework.mediaplayer.EqualizerBand
import dev.nucleusframework.mediaplayer.MediaDownloads
import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.PlaybackStats
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.VideoFrame
import dev.nucleusframework.mediaplayer.desktop.DataSourceServer
import dev.nucleusframework.mediaplayer.desktop.DesktopVideoSink
import dev.nucleusframework.mediaplayer.desktop.FailedSession
import dev.nucleusframework.mediaplayer.desktop.HeaderProxy
import dev.nucleusframework.mediaplayer.desktop.NativePlaybackSession
import dev.nucleusframework.mediaplayer.desktop.NativeVideoTexture
import dev.nucleusframework.mediaplayer.desktop.toEngineUri
import dev.nucleusframework.mediaplayer.engine.BandwidthMeter
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Windows: Media Foundation's media engine, frames handed to `TextureView` as shared D3D11 textures. */
internal class WindowsPlaybackEngine(
    private val videoSink: (() -> DesktopVideoSink)?,
) : PlaybackEngine {
    override fun open(
        item: MediaItem,
        listener: SessionListener,
    ): PlaybackSession {
        if (!WindowsMediaBridge.isLoaded) {
            return FailedSession.also {
                listener.onError(
                    SessionErrorKind.Unknown,
                    "nucleus_mediaplayer is not available",
                )
            }
        }
        // An app-supplied source reaches Media Foundation over loopback HTTP, with byte ranges.
        val source = DataSourceServer.uriFor(item.uri)
        // Media Foundation picks its HLS / DASH source from the URL's extension alone (neither a
        // source element's type nor the byte stream's content type changes it): an extensionless
        // manifest goes through the proxy under a path that has it.
        val manifestExtension =
            when (item.format) {
                AdaptiveFormat.HLS -> ".m3u8"
                AdaptiveFormat.DASH -> ".mpd"
                null -> null
            }
        val uri =
            toEngineUri(
                source
                    ?: MediaDownloads.storedUri(item.uri)
                    ?: HeaderProxy.uriFor(item.uri, item.headers, manifestExtension),
            )
        val session =
            WindowsMediaBridge.register { id ->
                WindowsPlaybackSession(id, listener, videoSink, uri, countsNetwork = source == null)
            }
        WindowsMediaBridge.nOpen(session.id, uri, videoSink == null)
        return session
    }
}

internal class WindowsPlaybackSession(
    id: Long,
    listener: SessionListener,
    videoSink: (() -> DesktopVideoSink)?,
    /** What Media Foundation opened, probed for its codecs when it fails. */
    private val engineUri: String,
    /** Whether the bytes Media Foundation downloads are network bytes (not an app source over loopback). */
    private val countsNetwork: Boolean,
) : NativePlaybackSession(id, listener, videoSink, WindowsMediaBridge::nBufferedRanges) {
    private val meter = BandwidthMeter()
    private var lastBytes = 0L

    // The first bytes are timed from the open.
    private var lastBytesAt = System.nanoTime()

    /**
     * Media Foundation names no codec in its errors: on a codec or source failure, the container is
     * read again (no decoding) for the codec the machine lacks, which the error then carries with
     * the Store extension that adds it. Off the caller's thread (a Media Foundation one).
     */
    override fun onError(
        kind: Int,
        message: String,
    ) {
        if (released) return
        val errorKind = SessionErrorKind.entries.getOrElse(kind) { SessionErrorKind.Unknown }
        if (errorKind != SessionErrorKind.Codec && errorKind != SessionErrorKind.Source) {
            return super.onError(kind, message)
        }
        Thread({
            val codec = WindowsCodecs.missingCodec(engineUri)
            if (released) return@Thread
            if (codec == null) {
                super.onError(kind, message)
            } else {
                listener.onCodecError(
                    "No $codec decoder on this machine ($message)",
                    codec,
                    WindowsCodecs.remedies(codec),
                )
            }
        }, "media-codec-probe").apply { isDaemon = true }.start()
    }

    override suspend fun captureFrame(): VideoFrame? =
        if (released) null else withContext(Dispatchers.IO) { WindowsMediaBridge.nCaptureFrame(id)?.toVideoFrame() }

    override fun play() = WindowsMediaBridge.nPlay(id)

    override fun pause() = WindowsMediaBridge.nPause(id)

    override fun seekTo(positionMs: Long) = WindowsMediaBridge.nSeek(id, positionMs)

    override fun setVolume(volume: Float) = WindowsMediaBridge.nSetVolume(id, volume)

    override fun setRate(rate: Float) = WindowsMediaBridge.nSetRate(id, rate)

    override val loopsNatively: Boolean get() = true

    override fun setLooping(looping: Boolean) = WindowsMediaBridge.nSetLooping(id, looping)

    override fun selectTrack(id: String) = WindowsMediaBridge.nSelectTrack(this.id, id)

    override fun clearTrackSelection(type: TrackType) =
        WindowsMediaBridge.nClearTrackSelection(
            id,
            when (type) {
                TrackType.AUDIO -> 0
                TrackType.VIDEO -> 1
                TrackType.TEXT -> 2
            },
        )

    override val positionMs: Long get() = WindowsMediaBridge.nPosition(id)

    override fun setAudioEffects(
        loudnessGainDb: Float,
        bands: List<EqualizerBand>,
    ) = WindowsMediaBridge.nSetAudioEffects(
        id,
        loudnessGainDb,
        FloatArray(bands.size) { bands[it].frequencyHz },
        FloatArray(bands.size) { bands[it].gainDb },
    )

    override val outputLevelDb: Float?
        get() = WindowsMediaBridge.nOutputLevel(id).takeUnless { it.isNaN() }

    override val stats: PlaybackStats
        get() {
            val s = WindowsMediaBridge.nStats(id) ?: return PlaybackStats()
            val bytes = if (countsNetwork) s.getOrElse(STAT_BYTES_DOWNLOADED) { 0L } else 0L
            meterBytes(bytes)
            return PlaybackStats(
                renderedFrames = s[0],
                droppedFrames = s[1],
                bufferedAheadMs = s[2],
                bytesReceived = bytes,
                downloadBitsPerSecond = meter.bitsPerSecond,
            )
        }

    /**
     * Media Foundation only counts the bytes it downloaded: each read that finds more is a transfer
     * of the difference over the time since the previous read (an estimate: the transfer may have
     * taken less).
     */
    @Synchronized
    private fun meterBytes(total: Long) {
        if (total <= lastBytes) return
        val now = System.nanoTime()
        meter.onTransfer(total - lastBytes, (now - lastBytesAt) / NANOS_PER_US)
        lastBytes = total
        lastBytesAt = now
    }

    override val seekableMs: LongRange?
        get() {
            val start = WindowsMediaBridge.nSeekableStart(id)
            val end = WindowsMediaBridge.nSeekableEnd(id)
            return if (start >= 0 && end > start) start..end else null
        }

    override val displayedFrameMs: Long? get() = WindowsMediaBridge.nDisplayedFrame(id).takeIf { it >= 0 }

    override fun releaseNative() {
        // Native release joins the render thread and shuts the engine down; it reports nothing afterwards.
        WindowsMediaBridge.nRelease(id)
        WindowsMediaBridge.unregister(id)
    }

    fun onTexture(
        sharedHandle: Long,
        width: Int,
        height: Int,
    ) = publishTexture(NativeVideoTexture.D3D11Shared(sharedHandle, width, height))
}

private const val NANOS_PER_US = 1_000L

// nStats: rendered frames, dropped frames, buffered ahead (ms), then the bytes downloaded.
private const val STAT_BYTES_DOWNLOADED = 3
