@file:OptIn(ExperimentalForeignApi::class)

package dev.nucleusframework.mediaplayer.ios

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.nucleusframework.mediaplayer.AudioMode
import dev.nucleusframework.mediaplayer.CacheConfig
import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi
import dev.nucleusframework.mediaplayer.InterruptionMode
import dev.nucleusframework.mediaplayer.IosVideoCache
import dev.nucleusframework.mediaplayer.engine.MediaInfo
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.pointed
import kotlinx.cinterop.reinterpret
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
import platform.AVFoundation.AVAssetVariant
import platform.AVFoundation.AVErrorContentIsNotAuthorized
import platform.AVFoundation.AVErrorContentIsUnavailable
import platform.AVFoundation.AVErrorDecodeFailed
import platform.AVFoundation.AVErrorDecoderNotFound
import platform.AVFoundation.AVErrorDecoderTemporarilyUnavailable
import platform.AVFoundation.AVErrorFailedToParse
import platform.AVFoundation.AVErrorFileFailedToParse
import platform.AVFoundation.AVErrorFileFormatNotRecognized
import platform.AVFoundation.AVErrorFormatUnsupported
import platform.AVFoundation.AVErrorNoDataCaptured
import platform.AVFoundation.AVFoundationErrorDomain
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerActionAtItemEndNone
import platform.AVFoundation.AVPlayerActionAtItemEndPause
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemErrorLogEvent
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeErrorKey
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemNewErrorLogEntryNotification
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay
import platform.AVFoundation.AVPlayerItemTrack
import platform.AVFoundation.AVPlayerTimeControlStatusPaused
import platform.AVFoundation.AVPlayerTimeControlStatusPlaying
import platform.AVFoundation.AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.AVURLAssetPreferPreciseDurationAndTimingKey
import platform.AVFoundation.actionAtItemEnd
import platform.AVFoundation.addPeriodicTimeObserverForInterval
import platform.AVFoundation.allowsExternalPlayback
import platform.AVFoundation.asset
import platform.AVFoundation.automaticallyWaitsToMinimizeStalling
import platform.AVFoundation.cancelPendingSeeks
import platform.AVFoundation.currentTime
import platform.AVFoundation.duration
import platform.AVFoundation.errorLog
import platform.AVFoundation.estimatedDataRate
import platform.AVFoundation.formatDescriptions
import platform.AVFoundation.loadValuesAsynchronouslyForKeys
import platform.AVFoundation.mediaType
import platform.AVFoundation.minFrameDuration
import platform.AVFoundation.naturalSize
import platform.AVFoundation.nominalFrameRate
import platform.AVFoundation.pause
import platform.AVFoundation.preferredTransform
import platform.AVFoundation.presentationSize
import platform.AVFoundation.rate
import platform.AVFoundation.removeTimeObserver
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVFoundation.seekToTime
import platform.AVFoundation.timeControlStatus
import platform.AVFoundation.tracks
import platform.AVFoundation.tracksWithMediaType
import platform.AVFoundation.variants
import platform.AVFoundation.volume
import platform.CoreFoundation.CFRelease
import platform.CoreGraphics.CGSize
import platform.CoreGraphics.CGSizeApplyAffineTransform
import platform.CoreMedia.CMAudioFormatDescriptionGetStreamBasicDescription
import platform.CoreMedia.CMTime
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMake
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSBundle
import platform.Foundation.NSError
import platform.Foundation.NSFileManager
import platform.Foundation.NSKeyValueObservingOptionInitial
import platform.Foundation.NSKeyValueObservingOptionNew
import platform.Foundation.NSKeyValueObservingProtocol
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOSStatusErrorDomain
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSThread
import platform.Foundation.NSURL
import platform.Foundation.NSURLErrorBadServerResponse
import platform.Foundation.NSURLErrorBadURL
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSURLErrorFileDoesNotExist
import platform.Foundation.NSURLErrorFileIsDirectory
import platform.Foundation.NSURLErrorNoPermissionsToReadFile
import platform.Foundation.NSURLErrorResourceUnavailable
import platform.Foundation.NSURLErrorUnsupportedURL
import platform.Foundation.NSURLErrorUserAuthenticationRequired
import platform.Foundation.NSUnderlyingErrorKey
import platform.Foundation.addObserver
import platform.Foundation.removeObserver
import platform.UniformTypeIdentifiers.UTType
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.concurrent.AtomicLong
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.math.roundToInt

/** iOS: one `AVPlayer` per session; every AVFoundation call and every event runs on the main queue. */
internal class IosPlaybackEngine(
    private val audioMode: AudioMode,
    cacheConfig: CacheConfig,
    /** Sees each item before its player exists (the conformance runner's decoder read-back). */
    private val onItem: ((AVPlayerItem) -> Unit)? = null,
) : PlaybackEngine {
    init {
        if (cacheConfig.enabled) IosVideoCache.configure(cacheConfig.maxCacheSizeBytes)
    }

    override fun open(
        uri: String,
        listener: SessionListener,
        headers: Map<String, String>,
    ): PlaybackSession = IosPlaybackSession(uri, audioMode, listener, onItem, headers)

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
@InternalMediaPlayerApi
public class IosVideoOutput internal constructor() {
    /** The session's player, null once released. */
    public var player: AVPlayer? by mutableStateOf(null)
        internal set
}

internal class IosPlaybackSession(
    uri: String,
    private val audioMode: AudioMode,
    private val listener: SessionListener,
    private val onItem: ((AVPlayerItem) -> Unit)? = null,
    private val headers: Map<String, String> = emptyMap(),
) : PlaybackSession {
    override val videoOutput: IosVideoOutput = IosVideoOutput()

    private var player: AVPlayer? = null
    private var item: AVPlayerItem? = null
    private var released = false
    private var errored = false
    private var ready = false
    private var buffering = false
    private var commandedPlaying = false
    private var looping = false
    private var rate = 1f
    private var seekToken = 0
    private var timeObserver: Any? = null
    private var endObserver: Any? = null
    private var failObserver: Any? = null
    private var errorLogObserver: Any? = null
    private var statusObserver: NSObject? = null
    private var controlObserver: NSObject? = null

    /** The position, read by the player's serialized context off the main queue. */
    private val cachedPosition = AtomicLong(0L)

    /** Duration of one video frame in seconds (0 without video): the paused frame's start is derived from it. */
    @Volatile
    private var frameDurationS = 0.0

    init {
        onMain { open(uri) }
    }

    private fun open(uri: String) {
        val url = toUrl(uri)
        if (url == null) {
            fail(SessionErrorKind.Source, "Not a URL or a path: $uri")
            return
        }
        // AVFoundation reports a missing file as an unspecific AVErrorUnknown: say what it is.
        if (url.isFileURL() && !NSFileManager.defaultManager.fileExistsAtPath(url.path ?: "")) {
            fail(SessionErrorKind.Source, "No such file: ${url.path}")
            return
        }
        configureAudioSession(audioMode)
        // Precise timing: exact durations and frame-exact seeks on every container.
        // AVURLAssetHTTPHeaderFieldsKey: AVFoundation's key for the request headers (every request
        // of the asset, HLS playlists and segments included).
        val options =
            if (headers.isEmpty()) {
                mapOf<Any?, Any?>(AVURLAssetPreferPreciseDurationAndTimingKey to true)
            } else {
                mapOf<Any?, Any?>(
                    AVURLAssetPreferPreciseDurationAndTimingKey to true,
                    "AVURLAssetHTTPHeaderFieldsKey" to headers,
                )
            }
        val asset = AVURLAsset.URLAssetWithURL(url, options)
        val newItem = AVPlayerItem(asset = asset)
        onItem?.invoke(newItem)
        val newPlayer =
            AVPlayer(playerItem = newItem).apply {
                actionAtItemEnd = AVPlayerActionAtItemEndPause // looping is setLooping's
                automaticallyWaitsToMinimizeStalling = true
                allowsExternalPlayback = false
            }
        item = newItem
        player = newPlayer
        videoOutput.player = newPlayer
        observe(newPlayer, newItem)
    }

    private fun observe(
        p: AVPlayer,
        i: AVPlayerItem,
    ) {
        // KVO fires on the thread that changed the value: hop to the main queue and read there.
        // item.error and the tracks are only touched on the main queue.
        statusObserver =
            i.observe("status", initial = true) {
                onMain {
                    when (i.status) {
                        AVPlayerItemStatusReadyToPlay -> loadThenReportReady(i)
                        AVPlayerItemStatusFailed -> fail(i.error)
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
                CMTimeMake(POSITION_INTERVAL_MS, MILLIS_SCALE),
                dispatch_get_main_queue(),
            ) { time ->
                if (ready && !released) cachedPosition.value = millisDown(time)
            }
        val center = NSNotificationCenter.defaultCenter
        endObserver =
            center.addObserverForName(AVPlayerItemDidPlayToEndTimeNotification, i, NSOperationQueue.mainQueue) { _ ->
                onMain { ended() }
            }
        failObserver =
            center.addObserverForName(
                AVPlayerItemFailedToPlayToEndTimeNotification,
                i,
                NSOperationQueue.mainQueue,
            ) { note ->
                onMain { fail(note?.userInfo?.get(AVPlayerItemFailedToPlayToEndTimeErrorKey) as? NSError) }
            }
        // HLS: a segment the server refuses is only an error log entry; AVPlayer would retry it and
        // stall (or skip it) without ever failing the item.
        errorLogObserver =
            center.addObserverForName(AVPlayerItemNewErrorLogEntryNotification, i, NSOperationQueue.mainQueue) { _ ->
                onMain { errorLogged(i) }
            }
    }

    private fun errorLogged(i: AVPlayerItem) {
        val event = i.errorLog()?.events?.lastOrNull() as? AVPlayerItemErrorLogEvent ?: return
        val status = event.errorStatusCode
        // An HTTP 4xx (as itself, or CoreMedia's -12938 "404" / -12939 / -12940): never retried.
        if (status in HTTP_CLIENT_ERRORS || status in CORE_MEDIA_HTTP_REFUSED) {
            fail(SessionErrorKind.Source, "HTTP $status: ${event.errorComment.orEmpty()} (${event.URI.orEmpty()})")
            player?.pause()
        }
    }

    private fun atEnd(i: AVPlayerItem): Boolean {
        val d = CMTimeGetSeconds(i.duration)
        return d.isFinite() && CMTimeGetSeconds(i.currentTime()) >= d - END_EPSILON_S
    }

    private fun ended() {
        if (!ready || errored) return
        val p = player ?: return
        if (looping) {
            // Rewound here, without a round trip through the player's context.
            seekToken++
            p.seekToTime(CMTimeMake(0, MILLIS_SCALE), zeroTolerance(), zeroTolerance())
            if (commandedPlaying) p.rate = rate
            cachedPosition.value = 0L
            listener.onLooped()
        } else {
            commandedPlaying = false
            listener.onEnded()
        }
    }

    private var loading = false

    /**
     * The asset's precise duration (every track, not the first one ready) and its tracks are
     * loaded before they are read: the duration read at readiness misses the audio's tail.
     */
    private fun loadThenReportReady(i: AVPlayerItem) {
        if (loading || ready) return
        loading = true
        i.asset.loadValuesAsynchronouslyForKeys(listOf("tracks", "duration", "variants")) { onMain { reportReady(i) } }
    }

    private fun reportReady(i: AVPlayerItem) {
        if (ready || released || errored) return
        ready = true
        val asset = i.asset
        // HLS: the asset has no tracks; the item has those of the variant being played, and the
        // duration (indefinite for a live playlist).
        val hls = asset.tracks.isEmpty()
        val itemTracks = if (hls) i.tracks.mapNotNull { (it as? AVPlayerItemTrack)?.assetTrack } else emptyList()
        val video =
            (if (hls) itemTracks.firstOrNull { it.mediaType == AVMediaTypeVideo } else null)
                ?: asset.tracksWithMediaType(AVMediaTypeVideo).firstOrNull() as? AVAssetTrack
        val audio =
            (if (hls) itemTracks.firstOrNull { it.mediaType == AVMediaTypeAudio } else null)
                ?: asset.tracksWithMediaType(AVMediaTypeAudio).firstOrNull() as? AVAssetTrack
        // The master playlist's FRAME-RATE: an HLS track does not carry its frame rate.
        val variantRate =
            (asset as? AVURLAsset)
                ?.variants
                ?.firstNotNullOfOrNull { (it as? AVAssetVariant)?.videoAttributes?.nominalFrameRate }
                ?.takeIf { it > 0 }
        var width = 0
        var height = 0
        var frameRate: Float? = null
        if (video != null) {
            // Displayed size: the stored size through the track's rotation (a "rotate 90" landscape
            // track is a portrait video). An HLS track may not know its size yet: the item does.
            val natural = if (video.naturalSize.isEmpty()) i.presentationSize else video.naturalSize
            CGSizeApplyAffineTransform(natural, video.preferredTransform).useContents {
                width = abs(this.width).roundToInt()
                height = abs(this.height).roundToInt()
            }
            if (video.nominalFrameRate > 0f) frameRate = video.nominalFrameRate
            if (frameRate == null && variantRate != null) frameRate = variantRate.toFloat()
            val minFrame = CMTimeGetSeconds(video.minFrameDuration)
            frameDurationS =
                when {
                    minFrame.isFinite() && minFrame > 0 -> minFrame
                    video.nominalFrameRate > 0f -> 1.0 / video.nominalFrameRate
                    variantRate != null -> 1.0 / variantRate
                    else -> 0.0
                }
        }
        var channels: Int? = null
        var sampleRate: Int? = null
        audio?.formatDescriptions?.firstOrNull()?.let { description ->
            // An NSArray element is an Objective-C object here: bridged back to its CF reference.
            val format = CFBridgingRetain(description) ?: return@let
            try {
                CMAudioFormatDescriptionGetStreamBasicDescription(format.reinterpret())?.pointed?.let { asbd ->
                    channels = asbd.mChannelsPerFrame.toInt().takeIf { it > 0 }
                    sampleRate = asbd.mSampleRate.roundToInt().takeIf { it > 0 }
                }
            } finally {
                CFRelease(format)
            }
        }
        val bitrate = listOfNotNull(video, audio).sumOf { it.estimatedDataRate.toDouble() }.toLong()
        val ext = (asset as? AVURLAsset)?.URL?.pathExtension.orEmpty()
        val d = if (hls) i.duration else asset.duration
        val durationMs = if (CMTimeGetSeconds(d).let { it.isFinite() && it > 0 }) millisDown(d) else 0L
        listener.onReady(
            MediaInfo(
                durationMs = durationMs,
                width = width,
                height = height,
                hasVideo = video != null,
                hasAudio = audio != null,
                mimeType =
                    ext.takeIf { it.isNotEmpty() }?.let {
                        UTType
                            .typeWithFilenameExtension(
                                it,
                            )?.preferredMIMEType
                    },
                bitrate = bitrate.takeIf { it > 0 },
                frameRate = frameRate,
                audioChannels = channels,
                audioSampleRate = sampleRate,
            ),
        )
    }

    private fun fail(error: NSError?) {
        val message =
            generateSequence(error) { it.userInfo[NSUnderlyingErrorKey] as? NSError }
                .joinToString(" / ") { "${it.domain} ${it.code}: ${it.localizedDescription}" }
                .ifEmpty { "AVFoundation failed with no error" }
        fail(classify(error), message)
    }

    private fun fail(
        kind: SessionErrorKind,
        message: String,
    ) {
        if (errored || released) return
        errored = true
        listener.onError(kind, message)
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

    /** Commands on a loaded, healthy session only. */
    private fun command(block: (AVPlayer) -> Unit) =
        onMain {
            val p = player
            if (p != null && !errored) block(p)
        }

    override fun play() =
        command { p ->
            commandedPlaying = true
            configureAudioSession(audioMode)
            p.rate = rate
        }

    override fun pause() =
        command { p ->
            commandedPlaying = false
            p.pause()
        }

    override fun seekTo(positionMs: Long) {
        // The position reads the target from the call on, before the main queue gets to it.
        cachedPosition.value = positionMs
        command { p ->
            val token = ++seekToken
            cachedPosition.value = positionMs
            // Zero tolerance: the frame containing the target, not the nearest key frame.
            p.seekToTime(
                CMTimeMake(positionMs, MILLIS_SCALE),
                zeroTolerance(),
                zeroTolerance(),
            ) { finished ->
                // A newer seek cancels this one (finished = false): only the latest is answered.
                if (finished) onMain { if (token == seekToken) listener.onSeekCompleted(positionMs) }
            }
        }
    }

    override fun setVolume(volume: Float) = command { it.volume = volume }

    override fun setRate(rate: Float) =
        command { p ->
            this.rate = rate
            // Setting the rate of a paused AVPlayer starts it: only applied now while playing.
            if (commandedPlaying) p.rate = rate
        }

    override val loopsNatively: Boolean get() = true

    override fun setLooping(looping: Boolean) =
        command { p ->
            this.looping = looping
            p.actionAtItemEnd = if (looping) AVPlayerActionAtItemEndNone else AVPlayerActionAtItemEndPause
        }

    override val positionMs: Long get() = cachedPosition.value

    /**
     * Paused, `AVPlayerLayer` shows the frame containing the player's time: its start, from the
     * track's frame duration (exact for constant frame rates, which is what `minFrameDuration` is).
     */
    override val displayedFrameMs: Long?
        get() {
            val frame = frameDurationS
            if (frame <= 0.0) return null
            val t = cachedPosition.value / MILLIS
            val start = kotlin.math.floor(t / frame + FRAME_EPSILON) * frame
            return kotlin.math
                .ceil(start * MILLIS - FRAME_EPSILON)
                .toLong()
                .coerceAtLeast(0L)
        }

    override fun release() {
        val work = {
            if (!released) {
                released = true
                val p = player
                timeObserver?.let { p?.removeTimeObserver(it) }
                val center = NSNotificationCenter.defaultCenter
                endObserver?.let { center.removeObserver(it) }
                failObserver?.let { center.removeObserver(it) }
                errorLogObserver?.let { center.removeObserver(it) }
                statusObserver?.let { item?.removeObserver(it, forKeyPath = "status") }
                controlObserver?.let { p?.removeObserver(it, forKeyPath = "timeControlStatus") }
                item?.cancelPendingSeeks()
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
        const val MILLIS_SCALE = 1000
        const val POSITION_INTERVAL_MS = 50L
        const val END_EPSILON_S = 0.05
        const val FRAME_EPSILON = 1e-6

        val URL_SOURCE_ERRORS =
            setOf(
                NSURLErrorFileDoesNotExist,
                NSURLErrorBadServerResponse,
                NSURLErrorUnsupportedURL,
                NSURLErrorBadURL,
                NSURLErrorNoPermissionsToReadFile,
                NSURLErrorResourceUnavailable,
                NSURLErrorUserAuthenticationRequired,
                NSURLErrorFileIsDirectory,
            )
        val AV_SOURCE_ERRORS =
            setOf(
                AVErrorFileFormatNotRecognized,
                AVErrorFileFailedToParse,
                AVErrorFailedToParse,
                AVErrorNoDataCaptured,
                AVErrorContentIsUnavailable,
                AVErrorContentIsNotAuthorized,
            )
        val AV_CODEC_ERRORS =
            setOf(
                AVErrorDecodeFailed,
                AVErrorDecoderNotFound,
                AVErrorDecoderTemporarilyUnavailable,
                AVErrorFormatUnsupported,
            )

        val HTTP_CLIENT_ERRORS = 400L..499L

        /** CoreMedia's refusals in an HLS error log: -12938 is a 404, -12939 / -12940 others. */
        val CORE_MEDIA_HTTP_REFUSED = -12940L..-12938L

        /** CoreMedia's HTTP statuses (-12938 is a 404, under an NSURL error). */
        val CORE_MEDIA_HTTP_ERRORS = -12949L..-12930L

        /** Same mapping as the macOS engine: the first error in the chain that says what it is. */
        fun classify(error: NSError?): SessionErrorKind {
            for (e in generateSequence(error) { it.userInfo[NSUnderlyingErrorKey] as? NSError }) {
                when (e.domain) {
                    NSURLErrorDomain ->
                        return if (e.code in URL_SOURCE_ERRORS) SessionErrorKind.Source else SessionErrorKind.Network
                    AVFoundationErrorDomain ->
                        when (e.code) {
                            in AV_SOURCE_ERRORS -> return SessionErrorKind.Source
                            in AV_CODEC_ERRORS -> return SessionErrorKind.Codec
                        }
                    NSOSStatusErrorDomain -> if (e.code in CORE_MEDIA_HTTP_ERRORS) return SessionErrorKind.Source
                }
            }
            return SessionErrorKind.Unknown
        }

        fun millisDown(t: CValue<CMTime>): Long =
            (CMTimeGetSeconds(t) * MILLIS + FRAME_EPSILON).toLong().coerceAtLeast(0L)

        /** A path, a `file:` URI (encoded or not, as `PlatformFile.getUri` builds them) or a URL. */
        fun toUrl(uri: String): NSURL? =
            when {
                uri.startsWith("/") -> NSURL.fileURLWithPath(uri)
                uri.startsWith("file:", ignoreCase = true) ->
                    NSURL.URLWithString(uri)?.takeIf { it.path != null }
                        ?: NSURL.fileURLWithPath("/" + uri.substringAfter(':').trimStart('/'))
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
    private val block: () -> Unit,
) : NSObject(),
    NSKeyValueObservingProtocol {
    override fun observeValueForKeyPath(
        keyPath: String?,
        ofObject: Any?,
        change: Map<Any?, *>?,
        context: COpaquePointer?,
    ) {
        block()
    }
}

private fun NSObject.observe(
    keyPath: String,
    initial: Boolean = false,
    block: () -> Unit,
): NSObject {
    val observer = KVOObserver(block)
    val options =
        if (initial) NSKeyValueObservingOptionNew or NSKeyValueObservingOptionInitial else NSKeyValueObservingOptionNew
    addObserver(observer, forKeyPath = keyPath, options = options, context = null)
    return observer
}

/** No tolerance on either side of a seek: the frame containing the target. */
private fun zeroTolerance(): CValue<CMTime> = CMTimeMake(0, 1)

private fun CValue<CGSize>.isEmpty(): Boolean = useContents { width <= 0.0 || height <= 0.0 }
