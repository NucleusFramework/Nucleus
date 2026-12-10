package dev.nucleusframework.mediaplayer.macos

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

/** macOS: AVPlayer, each frame drawn by Metal into an IOSurface that `TextureView` imports. */
internal class MacPlaybackEngine(
    private val videoSink: (() -> DesktopVideoSink)?,
) : PlaybackEngine {
    override fun open(
        item: MediaItem,
        listener: SessionListener,
    ): PlaybackSession {
        if (!MacMediaBridge.isLoaded) {
            return FailedSession.also {
                listener.onError(SessionErrorKind.Unknown, "nucleus_mediaplayer is not available")
            }
        }
        val session = MacMediaBridge.register { id -> MacPlaybackSession(id, listener, videoSink) }
        val uri =
            toEngineUri(
                DataSourceServer.uriFor(item.uri)
                    ?: MediaDownloads.storedUri(item.uri)
                    ?: HeaderProxy.uriFor(item.uri, item.headers),
            )
        val mimeType =
            when (item.format) {
                AdaptiveFormat.HLS -> "application/vnd.apple.mpegurl"
                AdaptiveFormat.DASH -> "application/dash+xml"
                null -> null
            }
        if (mimeType == null) {
            MacMediaBridge.nOpen(session.id, uri, videoSink == null)
        } else {
            try {
                MacMediaBridge.nOpenWithMimeType(session.id, uri, videoSink == null, mimeType)
            } catch (_: UnsatisfiedLinkError) {
                // An older native library can still try the URL through its usual format detection.
                MacMediaBridge.nOpen(session.id, uri, videoSink == null)
            }
        }
        return session
    }
}

internal class MacPlaybackSession(
    id: Long,
    listener: SessionListener,
    videoSink: (() -> DesktopVideoSink)?,
) : NativePlaybackSession(id, listener, videoSink, MacMediaBridge::nBufferedRanges) {
    override fun play() = MacMediaBridge.nPlay(id)

    override fun pause() = MacMediaBridge.nPause(id)

    override fun seekTo(positionMs: Long) = MacMediaBridge.nSeek(id, positionMs)

    override fun setSeekMode(mode: SeekMode) = MacMediaBridge.nSetSeekMode(id, mode == SeekMode.CLOSEST_SYNC)

    override val seeksToKeyFrames: Boolean get() = true

    override fun setVolume(volume: Float) = MacMediaBridge.nSetVolume(id, volume)

    override fun setRate(rate: Float) = MacMediaBridge.nSetRate(id, rate)

    override fun setPreservesPitch(preserves: Boolean) = MacMediaBridge.nSetPreservesPitch(id, preserves)

    override fun setAudioEffects(
        loudnessGainDb: Float,
        bands: List<EqualizerBand>,
    ) = MacMediaBridge.nSetAudioEffects(
        id,
        loudnessGainDb,
        FloatArray(bands.size) { bands[it].frequencyHz },
        FloatArray(bands.size) { bands[it].gainDb },
    )

    override val outputLevelDb: Float?
        get() = MacMediaBridge.nOutputLevel(id).takeUnless { it.isNaN() }

    override val loopsNatively: Boolean get() = true

    override fun setLooping(looping: Boolean) = MacMediaBridge.nSetLooping(id, looping)

    override fun selectTrack(id: String) = MacMediaBridge.nSelectTrack(this.id, id)

    override fun clearTrackSelection(type: TrackType) =
        MacMediaBridge.nClearTrackSelection(
            id,
            when (type) {
                TrackType.AUDIO -> 0
                TrackType.VIDEO -> 1
                TrackType.TEXT -> 2
            },
        )

    override val positionMs: Long get() = MacMediaBridge.nPosition(id)

    override val seekableMs: LongRange?
        get() {
            val start = MacMediaBridge.nSeekableStart(id)
            val end = MacMediaBridge.nSeekableEnd(id)
            return if (start >= 0 && end > start) start..end else null
        }

    override val stats: PlaybackStats
        get() {
            val s = MacMediaBridge.nStats(id) ?: return PlaybackStats()
            return PlaybackStats(renderedFrames = s[0], droppedFrames = s[1], bufferedAheadMs = s[2])
        }

    override val displayedFrameMs: Long? get() = MacMediaBridge.nDisplayedFrame(id).takeIf { it >= 0 }

    override fun releaseNative() {
        // Synchronous on the session's queue: nothing is reported once it returns.
        MacMediaBridge.nRelease(id)
        MacMediaBridge.unregister(id)
    }

    // The source retains the surface itself, so the native side may drop it on a reallocation.
    fun onTexture(
        ioSurface: Long,
        width: Int,
        height: Int,
    ) = publishTexture(NativeVideoTexture.IOSurface(ioSurface, width, height))
}
