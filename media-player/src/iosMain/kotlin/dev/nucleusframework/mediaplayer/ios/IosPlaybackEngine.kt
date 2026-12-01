@file:OptIn(ExperimentalForeignApi::class)

package dev.nucleusframework.mediaplayer.ios

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.nucleusframework.mediaplayer.AudioMode
import dev.nucleusframework.mediaplayer.CacheConfig
import dev.nucleusframework.mediaplayer.InterruptionMode
import dev.nucleusframework.mediaplayer.IosVideoCache
import dev.nucleusframework.mediaplayer.engine.MediaInfo
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryAmbient
import platform.AVFAudio.AVAudioSessionCategoryOptionDuckOthers
import platform.AVFAudio.AVAudioSessionCategoryOptionMixWithOthers
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionCategorySoloAmbient
import platform.AVFAudio.AVAudioSessionModeDefault
import platform.AVFAudio.AVAudioSessionModeMoviePlayback
import platform.AVFAudio.setActive
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerActionAtItemEndPause
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay
import platform.AVFoundation.AVPlayerTimeControlStatusPaused
import platform.AVFoundation.AVPlayerTimeControlStatusPlaying
import platform.AVFoundation.AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.addPeriodicTimeObserverForInterval
import platform.AVFoundation.currentTime
import platform.AVFoundation.duration
import platform.AVFoundation.estimatedDataRate
import platform.AVFoundation.naturalSize
import platform.AVFoundation.nominalFrameRate
import platform.AVFoundation.pause
import platform.AVFoundation.playImmediatelyAtRate
import platform.AVFoundation.presentationSize
import platform.AVFoundation.rate
import platform.AVFoundation.removeTimeObserver
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVFoundation.seekToTime
import platform.AVFoundation.timeControlStatus
import platform.AVFoundation.tracksWithMediaType
import platform.AVFoundation.volume
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.Foundation.NSBundle
import platform.Foundation.NSKeyValueChangeNewKey
import platform.Foundation.NSKeyValueObservingOptionNew
import platform.Foundation.NSKeyValueObservingProtocol
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSThread
import platform.Foundation.NSURL
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.addObserver
import platform.Foundation.removeObserver
import platform.darwin.NSEC_PER_SEC
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/** iOS: one `AVPlayer` per session; every AVFoundation call runs on the main queue. */
internal class IosPlaybackEngine(
    private val audioMode: AudioMode,
    cacheConfig: CacheConfig,
) : PlaybackEngine {
    init {
        if (cacheConfig.enabled) IosVideoCache.configure(cacheConfig.maxCacheSizeBytes)
    }

    override fun open(
        uri: String,
        listener: SessionListener,
    ): PlaybackSession = IosPlaybackSession(uri, audioMode, listener)

    override fun assetUri(fileName: String): String? {
        val name = fileName.substringBeforeLast(".")
        val ext = fileName.substringAfterLast(".", "")
        return NSBundle.mainBundle
            .pathForResource(
                name,
                ext.ifEmpty { null },
            )?.let { NSURL.fileURLWithPath(it).absoluteString }
    }

    override fun clearCache() = IosVideoCache.clear()
}

/** What the surface's `AVPlayerLayer` shows; observable so the surface follows reopened sessions. */
internal class IosVideoOutput {
    var player: AVPlayer? by mutableStateOf(null)
}

internal class IosPlaybackSession(
    uri: String,
    private val audioMode: AudioMode,
    private val listener: SessionListener,
) : PlaybackSession {
    override val videoOutput: IosVideoOutput = IosVideoOutput()

    private var player: AVPlayer? = null
    private var item: AVPlayerItem? = null
    private var released = false
    private var ready = false
    private var buffering = false
    private var commandedPlaying = false
    private var cachedPosition = 0L
    private var timeObserver: Any? = null
    private var endObserver: Any? = null
    private var statusObserver: NSObject? = null
    private var controlObserver: NSObject? = null

    init {
        onMain {
            val url = toUrl(uri)
            if (url == null) {
                listener.onError(SessionErrorKind.Source, "Not a URL or a path: $uri")
                return@onMain
            }
            configureAudioSession(audioMode)
            val newItem = AVPlayerItem(AVURLAsset.URLAssetWithURL(url, null))
            val newPlayer =
                AVPlayer(playerItem = newItem).apply {
                    actionAtItemEnd = AVPlayerActionAtItemEndPause // looping is common code
                    automaticallyWaitsToMinimizeStalling = true
                    allowsExternalPlayback = false
                }
            item = newItem
            player = newPlayer
            videoOutput.player = newPlayer
            observe(newPlayer, newItem)
        }
    }

    private fun observe(
        p: AVPlayer,
        i: AVPlayerItem,
    ) {
        // KVO fires on the thread that changed the value: hop to the main queue and read there.
        // item.error and the tracks are only touched on the main queue (they throw elsewhere).
        statusObserver =
            i.observe("status") {
                onMain {
                    when (i.status) {
                        AVPlayerItemStatusReadyToPlay -> reportReady(i)
                        AVPlayerItemStatusFailed -> fail(i)
                        else -> Unit
                    }
                }
            }
        controlObserver =
            p.observe("timeControlStatus") {
                onMain {
                    if (!ready) return@onMain
                    when (p.timeControlStatus) {
                        AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate -> setBuffering(true)
                        AVPlayerTimeControlStatusPlaying -> setBuffering(false)
                        AVPlayerTimeControlStatusPaused -> {
                            setBuffering(false)
                            // An interruption (call, Siri, another app's audio) pauses on its own.
                            if (commandedPlaying && !atEnd(i)) {
                                commandedPlaying = false
                                listener.onPausedByEngine()
                            }
                        }
                        else -> Unit
                    }
                }
            }
        timeObserver =
            p.addPeriodicTimeObserverForInterval(
                CMTimeMakeWithSeconds(POSITION_INTERVAL_S, NSEC_PER_SEC.toInt()),
                dispatch_get_main_queue(),
            ) { time ->
                if (ready) cachedPosition = (CMTimeGetSeconds(time) * MILLIS).toLong().coerceAtLeast(0L)
            }
        endObserver =
            NSNotificationCenter.defaultCenter.addObserverForName(
                AVPlayerItemDidPlayToEndTimeNotification,
                i,
                NSOperationQueue.mainQueue,
            ) { _ ->
                if (!released && ready) {
                    commandedPlaying = false
                    listener.onEnded()
                }
            }
    }

    private fun atEnd(i: AVPlayerItem): Boolean {
        val d = CMTimeGetSeconds(i.duration)
        return d.isFinite() && CMTimeGetSeconds(i.currentTime()) >= d - END_EPSILON_S
    }

    private fun reportReady(i: AVPlayerItem) {
        if (ready || released) return
        ready = true
        val d = CMTimeGetSeconds(i.duration)
        var width = 0
        var height = 0
        i.presentationSize.useContents {
            width = this.width.toInt()
            height = this.height.toInt()
        }
        var frameRate: Float? = null
        var bitrate: Long? = null
        val asset = i.asset
        (asset.tracksWithMediaType(AVMediaTypeVideo).firstOrNull() as? AVAssetTrack)?.let { t ->
            if (t.nominalFrameRate > 0f) frameRate = t.nominalFrameRate
            if (t.estimatedDataRate > 0f) bitrate = t.estimatedDataRate.toLong()
            if (width <= 0) {
                t.naturalSize.useContents {
                    width = this.width.toInt()
                    height = this.height.toInt()
                }
            }
        }
        val hasAudio = asset.tracksWithMediaType(AVMediaTypeAudio).isNotEmpty()
        listener.onReady(
            MediaInfo(
                durationMs = if (d.isFinite() && d > 0) (d * MILLIS).toLong() else 0L,
                width = width,
                height = height,
                hasAudio = hasAudio,
                // AVFoundation reports no channel count or sample rate without decoding the format
                // descriptions; unreported fields stay null rather than guessed.
                frameRate = frameRate,
                bitrate = bitrate,
            ),
        )
    }

    private fun fail(i: AVPlayerItem) {
        val error = i.error
        val code = error?.code ?: 0L
        val kind =
            when {
                error == null -> SessionErrorKind.Unknown
                error.domain == NSURLErrorDomain ->
                    when (code) {
                        // file does not exist, bad server response (HTTP 4xx/5xx), unsupported URL
                        in URL_SOURCE_ERRORS -> SessionErrorKind.Source
                        else -> SessionErrorKind.Network
                    }
                // AVErrorFileFormatNotRecognized, AVErrorFailedToParse, AVErrorNoDataCaptured
                code in AV_SOURCE_ERRORS -> SessionErrorKind.Source
                // AVErrorDecodeFailed, AVErrorDecoderNotFound, AVErrorFormatUnsupported
                code in AV_CODEC_ERRORS -> SessionErrorKind.Codec
                else -> SessionErrorKind.Unknown
            }
        listener.onError(kind, "${error?.domain} ${error?.code}: ${error?.localizedDescription}")
    }

    private fun setBuffering(value: Boolean) {
        if (buffering == value) return
        buffering = value
        listener.onBuffering(value)
    }

    private fun onMain(block: () -> Unit) {
        if (NSThread.isMainThread) {
            if (!released) block()
        } else {
            dispatch_async(dispatch_get_main_queue()) { if (!released) block() }
        }
    }

    override fun play() =
        onMain {
            commandedPlaying = true
            configureAudioSession(audioMode)
            player?.playImmediatelyAtRate(rate)
        }

    override fun pause() =
        onMain {
            commandedPlaying = false
            player?.pause()
        }

    override fun seekTo(positionMs: Long) =
        onMain {
            val p = player ?: return@onMain
            cachedPosition = positionMs
            val zero = CMTimeMake(0, 1)
            p.seekToTime(CMTimeMakeWithSeconds(positionMs / MILLIS, NSEC_PER_SEC.toInt()), zero, zero) { finished ->
                if (finished) {
                    dispatch_async(dispatch_get_main_queue()) {
                        if (!released) listener.onSeekCompleted(positionMs)
                    }
                }
            }
        }

    override fun setVolume(volume: Float) = onMain { player?.volume = volume }

    private var rate = 1f

    override fun setRate(rate: Float) =
        onMain {
            this.rate = rate
            // Setting the rate of a paused AVPlayer starts it: only apply it while playing.
            player?.let { if (it.rate != 0f) it.rate = rate }
        }

    override val positionMs: Long get() = cachedPosition

    override fun release() {
        val work = {
            if (!released) {
                released = true
                val p = player
                timeObserver?.let { p?.removeTimeObserver(it) }
                endObserver?.let { NSNotificationCenter.defaultCenter.removeObserver(it) }
                statusObserver?.let { item?.removeObserver(it, forKeyPath = "status") }
                controlObserver?.let { p?.removeObserver(it, forKeyPath = "timeControlStatus") }
                p?.pause()
                p?.replaceCurrentItemWithPlayerItem(null)
                videoOutput.player = null
                player = null
                item = null
            }
        }
        if (NSThread.isMainThread) work() else dispatch_async(dispatch_get_main_queue(), work)
    }

    private companion object {
        const val MILLIS = 1000.0
        const val POSITION_INTERVAL_S = 0.05
        const val END_EPSILON_S = 0.05

        // NSURLErrorDomain
        const val URL_FILE_MISSING = -1100L
        const val URL_BAD_RESPONSE = -1011L
        const val URL_UNSUPPORTED = -1002L
        const val URL_NO_PERMISSION = -1102L

        // AVFoundationErrorDomain
        const val AV_FORMAT_NOT_RECOGNIZED = -11828L
        const val AV_FAILED_TO_PARSE = -11829L
        const val AV_NO_DATA = -11850L
        const val AV_DECODE_FAILED = -11821L
        const val AV_DECODER_NOT_FOUND = -11833L
        const val AV_FORMAT_UNSUPPORTED = -11822L

        val URL_SOURCE_ERRORS = setOf(URL_FILE_MISSING, URL_BAD_RESPONSE, URL_UNSUPPORTED, URL_NO_PERMISSION)
        val AV_SOURCE_ERRORS = setOf(AV_FORMAT_NOT_RECOGNIZED, AV_FAILED_TO_PARSE, AV_NO_DATA)
        val AV_CODEC_ERRORS = setOf(AV_DECODE_FAILED, AV_DECODER_NOT_FOUND, AV_FORMAT_UNSUPPORTED)

        fun toUrl(uri: String): NSURL? =
            when {
                uri.startsWith("/") -> NSURL.fileURLWithPath(uri)
                else -> NSURL.URLWithString(uri)
            }
    }
}

private fun configureAudioSession(audioMode: AudioMode) {
    val session = AVAudioSession.sharedInstance()
    val category =
        if (audioMode.playsInSilentMode) {
            AVAudioSessionCategoryPlayback
        } else {
            when (audioMode.interruptionMode) {
                InterruptionMode.DoNotMix -> AVAudioSessionCategorySoloAmbient
                InterruptionMode.MixWithOthers, InterruptionMode.DuckOthers -> AVAudioSessionCategoryAmbient
            }
        }
    val mode = if (audioMode.playsInSilentMode) AVAudioSessionModeMoviePlayback else AVAudioSessionModeDefault
    val options: ULong =
        when (audioMode.interruptionMode) {
            InterruptionMode.DoNotMix -> 0u
            InterruptionMode.MixWithOthers -> AVAudioSessionCategoryOptionMixWithOthers
            InterruptionMode.DuckOthers ->
                AVAudioSessionCategoryOptionMixWithOthers or
                    AVAudioSessionCategoryOptionDuckOthers
        }
    session.setCategory(category, mode = mode, options = options, error = null)
    session.setActive(true, error = null)
}

private class KVOObserver(
    private val block: (Any?) -> Unit,
) : NSObject(),
    NSKeyValueObservingProtocol {
    override fun observeValueForKeyPath(
        keyPath: String?,
        ofObject: Any?,
        change: Map<Any?, *>?,
        context: COpaquePointer?,
    ) {
        block(change?.get(NSKeyValueChangeNewKey))
    }
}

private fun NSObject.observe(
    keyPath: String,
    block: (Any?) -> Unit,
): NSObject {
    val observer = KVOObserver(block)
    addObserver(observer, forKeyPath = keyPath, options = NSKeyValueObservingOptionNew, context = null)
    return observer
}
