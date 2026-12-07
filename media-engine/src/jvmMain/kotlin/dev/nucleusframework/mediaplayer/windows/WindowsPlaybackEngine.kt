package dev.nucleusframework.mediaplayer.windows

import dev.nucleusframework.mediaplayer.AdaptiveFormat
import dev.nucleusframework.mediaplayer.EqualizerBand
import dev.nucleusframework.mediaplayer.MediaDownloads
import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.PlaybackStats
import dev.nucleusframework.mediaplayer.TrackType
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
        val session = WindowsMediaBridge.register { id -> WindowsPlaybackSession(id, listener, videoSink) }
        val uri = toEngineUri(MediaDownloads.storedUri(item.uri) ?: HeaderProxy.uriFor(item.uri, item.headers))
        val mimeType =
            when (item.format) {
                AdaptiveFormat.HLS -> "application/vnd.apple.mpegurl"
                AdaptiveFormat.DASH -> "application/dash+xml"
                null -> null
            }
        if (mimeType == null) {
            WindowsMediaBridge.nOpen(session.id, uri, videoSink == null)
        } else {
            try {
                WindowsMediaBridge.nOpenWithMimeType(session.id, uri, videoSink == null, mimeType)
            } catch (_: UnsatisfiedLinkError) {
                // An older native library can still try the URL through its usual format detection.
                WindowsMediaBridge.nOpen(session.id, uri, videoSink == null)
            }
        }
        return session
    }
}

internal class WindowsPlaybackSession(
    id: Long,
    listener: SessionListener,
    videoSink: (() -> DesktopVideoSink)?,
) : NativePlaybackSession(id, listener, videoSink, WindowsMediaBridge::nBufferedRanges) {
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
            return PlaybackStats(renderedFrames = s[0], droppedFrames = s[1], bufferedAheadMs = s[2])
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
