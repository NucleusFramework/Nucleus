package dev.nucleusframework.mediaplayer.windows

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
import java.util.logging.Logger

// NUCLEUS_MEDIA_TRACE=1: the sessions' events through java.util.logging (INFO), as the natives print theirs.
private val TRACE_LOG: Logger? =
    if (System.getenv("NUCLEUS_MEDIA_TRACE") == "1") {
        Logger.getLogger("dev.nucleusframework.mediaplayer.demuxed")
    } else {
        null
    }

/**
 * Windows, for Matroska / WebM, Ogg and FLV: demuxed in Kotlin, decoded by Media Foundation's
 * decoder MFTs and played through WASAPI ([WindowsSampleRenderer]). Media Foundation refuses Ogg
 * and FLV, and its Matroska source reports no subtitle track; this engine gives every container
 * the same tracks, subtitles and captions as on macOS.
 */
internal class WindowsDemuxedEngine(
    private val videoSink: (() -> DesktopVideoSink)?,
) : PlaybackEngine {
    override fun open(
        item: MediaItem,
        listener: SessionListener,
    ): PlaybackSession {
        if (!WindowsMediaBridge.isLoaded) {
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
            rendererFactory = { WindowsSampleRenderer.create(it, sink) },
            ioDispatcher = Dispatchers.IO,
            videoOutput = sink,
            trace = TRACE_LOG?.let { log -> { message -> log.info(message) } },
            codecRemedies = WindowsCodecs::remedies,
        )
    }
}
