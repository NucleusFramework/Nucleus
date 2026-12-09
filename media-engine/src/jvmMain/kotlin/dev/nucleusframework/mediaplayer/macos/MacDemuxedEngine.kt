package dev.nucleusframework.mediaplayer.macos

import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.desktop.DemuxedSources
import dev.nucleusframework.mediaplayer.desktop.DesktopVideoSink
import dev.nucleusframework.mediaplayer.desktop.FailedSession
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener
import dev.nucleusframework.mediaplayer.engine.demuxed.DemuxedPlaybackSession
import kotlinx.coroutines.Dispatchers

/**
 * macOS, for the containers AVPlayer refuses (Matroska / WebM, Ogg, FLV): demuxed in Kotlin,
 * decoded by VideoToolbox and AudioToolbox ([MacSampleRenderer]).
 */
internal class MacDemuxedEngine(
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
        val sink = videoSink?.invoke()
        return DemuxedPlaybackSession(
            item = item,
            listener = listener,
            audioOnly = sink == null,
            openSource = DemuxedSources::open,
            rendererFactory = { MacSampleRenderer.create(it, sink) },
            ioDispatcher = Dispatchers.IO,
            videoOutput = sink,
        )
    }
}
