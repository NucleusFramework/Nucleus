@file:OptIn(ExperimentalForeignApi::class)

package dev.nucleusframework.mediaplayer.ios

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.nucleusframework.mediaplayer.AdaptiveFormat
import dev.nucleusframework.mediaplayer.AudioMode
import dev.nucleusframework.mediaplayer.BufferedRange
import dev.nucleusframework.mediaplayer.CacheConfig
import dev.nucleusframework.mediaplayer.EqualizerBand
import dev.nucleusframework.mediaplayer.ID3_SCHEME
import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi
import dev.nucleusframework.mediaplayer.InterruptionMode
import dev.nucleusframework.mediaplayer.IosVideoCache
import dev.nucleusframework.mediaplayer.MediaDownloads
import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.PlaybackStats
import dev.nucleusframework.mediaplayer.SeekMode
import dev.nucleusframework.mediaplayer.TimedMetadata
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.engine.MediaInfo
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.cValue
import kotlinx.cinterop.pointed
import kotlinx.cinterop.readValue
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
import platform.AVFoundation.AVAudioTimePitchAlgorithmSpectral
import platform.AVFoundation.AVAudioTimePitchAlgorithmVarispeed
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
import platform.AVFoundation.AVPlayerItemAccessLogEvent
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemErrorLogEvent
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeErrorKey
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemMediaSelectionDidChangeNotification
import platform.AVFoundation.AVPlayerItemMetadataOutput
import platform.AVFoundation.AVPlayerItemNewErrorLogEntryNotification
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay
import platform.AVFoundation.AVPlayerItemTrack
import platform.AVFoundation.AVPlayerTimeControlStatusPaused
import platform.AVFoundation.AVPlayerTimeControlStatusPlaying
import platform.AVFoundation.AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
import platform.AVFoundation.AVSampleCursor
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.AVURLAssetOverrideMIMETypeKey
import platform.AVFoundation.AVURLAssetPreferPreciseDurationAndTimingKey
import platform.AVFoundation.CMTimeRangeValue
import platform.AVFoundation.accessLog
import platform.AVFoundation.actionAtItemEnd
import platform.AVFoundation.addOutput
import platform.AVFoundation.addPeriodicTimeObserverForInterval
import platform.AVFoundation.allowsExternalPlayback
import platform.AVFoundation.appliesMediaSelectionCriteriaAutomatically
import platform.AVFoundation.asset
import platform.AVFoundation.audioMix
import platform.AVFoundation.audioTimePitchAlgorithm
import platform.AVFoundation.automaticallyWaitsToMinimizeStalling
import platform.AVFoundation.canProvideSampleCursors
import platform.AVFoundation.cancelPendingSeeks
import platform.AVFoundation.currentSampleSyncInfo
import platform.AVFoundation.currentTime
import platform.AVFoundation.duration
import platform.AVFoundation.enabled
import platform.AVFoundation.errorLog
import platform.AVFoundation.estimatedDataRate
import platform.AVFoundation.formatDescriptions
import platform.AVFoundation.loadValuesAsynchronouslyForKeys
import platform.AVFoundation.loadedTimeRanges
import platform.AVFoundation.makeSampleCursorWithPresentationTimeStamp
import platform.AVFoundation.mediaType
import platform.AVFoundation.minFrameDuration
import platform.AVFoundation.naturalSize
import platform.AVFoundation.nominalFrameRate
import platform.AVFoundation.pause
import platform.AVFoundation.preferredTransform
import platform.AVFoundation.presentationSize
import platform.AVFoundation.presentationTimeStamp
import platform.AVFoundation.rate
import platform.AVFoundation.removeTimeObserver
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVFoundation.seekToTime
import platform.AVFoundation.seekableTimeRanges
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
import platform.CoreMedia.CMTimeRange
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
import platform.Foundation.NSProcessInfo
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
import platform.Foundation.NSValue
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
    /** An audio player: the item's video tracks are disabled, the picture never decoded. */
    private val audioOnly: Boolean = false,
) : PlaybackEngine {
    init {
        if (cacheConfig.enabled) IosVideoCache.configure(cacheConfig.maxCacheSizeBytes)
    }

    override fun open(
        item: MediaItem,
        listener: SessionListener,
    ): PlaybackSession {
        val stored = MediaDownloads.storedUri(item.uri)
        val source = if (stored == null) item else MediaItem(stored)
        return IosPlaybackSession(source, audioMode, listener, onItem, audioOnly)
    }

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

@Suppress("TooManyFunctions") // the engine SPI, one override per capability
internal class IosPlaybackSession(
    source: MediaItem,
    private val audioMode: AudioMode,
    private val listener: SessionListener,
    private val onItem: ((AVPlayerItem) -> Unit)? = null,
    private val audioOnly: Boolean = false,
) : PlaybackSession {
    override val videoOutput: IosVideoOutput = IosVideoOutput()

    private val tracks = IosTracks(listener)
    private val effects = IosAudioEffects()
    private var effectsWanted = false
    private var effectsInstalled = false
    private var closestSync = false
    private var preservesPitch = true
    private var live = false
    private var videoTrack: AVAssetTrack? = null
    private var audioTrack: AVAssetTrack? = null
    private var metadataOutput: AVPlayerItemMetadataOutput? = null
    private var metadataDelegate: NSObject? = null

    /** Stats, the live window and media played, kept by the position observer off the main queue's readers. */
    private val playedMs = AtomicLong(0L)
    private val dropped = AtomicLong(0L)
    private val bufferedAhead = AtomicLong(0L)
    private val seekableStart = AtomicLong(-1L)
    private val seekableEnd = AtomicLong(-1L)
    private var lastTickMs = -1L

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

    @Volatile
    override var bufferedRanges: List<BufferedRange> = emptyList()
        private set

    private var rangesObserver: NSObject? = null
    private var statusObserver: NSObject? = null
    private var controlObserver: NSObject? = null

    /** The position, read by the player's serialized context off the main queue. */
    private val cachedPosition = AtomicLong(0L)

    /** Duration of one video frame in seconds (0 without video): the paused frame's start is derived from it. */
    @Volatile
    private var frameDurationS = 0.0

    init {
        onMain { open(source) }
    }

    private fun open(source: MediaItem) {
        val uri = source.uri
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
        val options = mutableMapOf<Any?, Any?>(AVURLAssetPreferPreciseDurationAndTimingKey to true)
        if (source.headers.isNotEmpty()) options["AVURLAssetHTTPHeaderFieldsKey"] = source.headers
        val format = source.format
        if (format != null &&
            NSProcessInfo.processInfo.isOperatingSystemAtLeastVersion(cValue { majorVersion = MIME_OVERRIDE_IOS })
        ) {
            options[AVURLAssetOverrideMIMETypeKey] =
                when (format) {
                    AdaptiveFormat.HLS -> "application/vnd.apple.mpegurl"
                    AdaptiveFormat.DASH -> "application/dash+xml"
                }
        }
        val asset = AVURLAsset.URLAssetWithURL(url, options)
        val newItem = AVPlayerItem(asset = asset)
        newItem.audioTimePitchAlgorithm = pitchAlgorithm(preservesPitch)
        // Timed ID3 of an HLS stream, delivered when playback reaches it.
        val delegate = MetadataDelegate { value, id, data, atMs -> onMain { timedId3(value, id, data, atMs) } }
        metadataDelegate = delegate
        metadataOutput =
            AVPlayerItemMetadataOutput(identifiers = null).also {
                it.setDelegate(delegate, dispatch_get_main_queue())
                newItem.addOutput(it)
            }
        onItem?.invoke(newItem)
        val newPlayer =
            AVPlayer(playerItem = newItem).apply {
                actionAtItemEnd = AVPlayerActionAtItemEndPause // looping is setLooping's
                automaticallyWaitsToMinimizeStalling = true
                allowsExternalPlayback = false
                // The stream's default audio and no subtitles, as on every platform: not the
                // system's languages (nor its machine-translated subtitles).
                appliesMediaSelectionCriteriaAutomatically = false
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
        rangesObserver =
            i.observe("loadedTimeRanges", initial = true) {
                onMain {
                    bufferedRanges =
                        i.loadedTimeRanges.mapNotNull { value ->
                            (value as? NSValue)?.CMTimeRangeValue?.useContents {
                                val from = CMTimeGetSeconds(start.readValue())
                                BufferedRange(from, from + CMTimeGetSeconds(duration.readValue()))
                            }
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
                if (ready && !released) {
                    val ms = millisDown(time)
                    cachedPosition.value = ms
                    tick(i, ms)
                }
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
        selectionObserver =
            center.addObserverForName(
                AVPlayerItemMediaSelectionDidChangeNotification,
                i,
                NSOperationQueue.mainQueue,
            ) { _ ->
                onMain { if (ready) tracks.report(i, videoSize()) }
            }
    }

    private var selectionObserver: Any? = null
    private var reportedWidth = 0
    private var reportedHeight = 0

    private fun videoSize(): Pair<Int, Int> = reportedWidth to reportedHeight

    /** At the position's rate (main queue): media played, stats, the live window, a variant switch. */
    private fun tick(
        i: AVPlayerItem,
        positionMs: Long,
    ) {
        val p = player ?: return
        // Frames shown: AVPlayerLayer counts none, so the media played at the track's frame rate.
        if (p.rate != 0f && lastTickMs >= 0 && positionMs > lastTickMs) {
            playedMs.value += (positionMs - lastTickMs).coerceAtMost(MAX_TICK_GAP_MS)
        }
        lastTickMs = positionMs
        var ahead = 0L
        i.loadedTimeRanges.forEach { v ->
            (v as? NSValue)?.CMTimeRangeValue?.let { r ->
                val start = millisDown(r.useContents { start.readValue() })
                val end = start + millisDown(r.useContents { duration.readValue() })
                if (positionMs in start..end) ahead = end - positionMs
            }
        }
        bufferedAhead.value = ahead
        dropped.value =
            i.accessLog()?.events?.sumOf { e ->
                (e as? AVPlayerItemAccessLogEvent)?.numberOfDroppedVideoFrames?.takeIf { it > 0 } ?: 0L
            } ?: 0L
        if (live) updateWindow(i)
        if (!audioOnly) {
            // An adaptive stream switched variant.
            val size = i.presentationSize
            val w = size.useContents { width.roundToInt() }
            val h = size.useContents { height.roundToInt() }
            val changed = w != reportedWidth || h != reportedHeight
            if (w > 0 && h > 0 && changed && !rotated) {
                reportedWidth = w
                reportedHeight = h
                listener.onVideoSize(w, h)
                tracks.report(i, videoSize())
            }
        }
    }

    private var rotated = false

    /**
     * The DVR window: from the first seekable range's start to the last one's end. AVPlayer's
     * seekable ranges stop three target durations before the live edge, yet it seeks exactly into
     * what it has loaded past them: the window reaches the end of that too.
     */
    private fun updateWindow(i: AVPlayerItem) {
        val ranges = i.seekableTimeRanges.mapNotNull { (it as? NSValue)?.CMTimeRangeValue }
        if (ranges.isEmpty()) return

        fun startOf(r: CValue<CMTimeRange>) = millisDown(r.useContents { start.readValue() })

        fun endOf(r: CValue<CMTimeRange>) = startOf(r) + millisDown(r.useContents { duration.readValue() })
        var end = endOf(ranges.last())
        i.loadedTimeRanges.forEach { v -> (v as? NSValue)?.CMTimeRangeValue?.let { end = maxOf(end, endOf(it)) } }
        seekableStart.value = startOf(ranges.first())
        seekableEnd.value = end
    }

    private fun timedId3(
        value: String,
        id: String,
        data: String,
        atMs: Long,
    ) {
        if (released || errored || !ready) return
        listener.onTimedMetadata(TimedMetadata(ID3_SCHEME, value, id, data, atMs, 0L))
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
        i.asset.loadValuesAsynchronouslyForKeys(
            listOf("tracks", "duration", "variants", "availableMediaCharacteristicsWithMediaSelectionOptions"),
        ) { onMain { reportReady(i) } }
    }

    private fun reportReady(i: AVPlayerItem) {
        if (ready || released || errored) return
        ready = true
        val asset = i.asset
        // HLS: the asset has no tracks; the item has those of the variant being played, and the
        // duration (indefinite for a live playlist).
        val hls = asset.tracks.isEmpty()
        val video = firstTrack(i, AVMediaTypeVideo, hls)
        val audio = firstTrack(i, AVMediaTypeAudio, hls)
        // The master playlist's FRAME-RATE: an HLS track does not carry its frame rate.
        val variantRate =
            (asset as? AVURLAsset)
                ?.variants
                ?.firstNotNullOfOrNull { (it as? AVAssetVariant)?.videoAttributes?.nominalFrameRate }
                ?.takeIf { it > 0 }
        val shape = video?.let { shapeOf(it, i, variantRate) }
        var width = shape?.width ?: 0
        var height = shape?.height ?: 0
        val frameRate = shape?.frameRate
        frameDurationS = shape?.frameDurationS ?: 0.0
        rotated = shape?.rotated == true
        val (channels, sampleRate) = audio?.let(::audioFormatOf) ?: (null to null)
        reportedWidth = width
        reportedHeight = height
        videoTrack = video
        audioTrack = audio
        val bitrate = listOfNotNull(video, audio).sumOf { it.estimatedDataRate.toDouble() }.toLong()
        val ext = (asset as? AVURLAsset)?.URL?.pathExtension.orEmpty()
        val d = if (hls) i.duration else asset.duration
        val durationMs = if (CMTimeGetSeconds(d).let { it.isFinite() && it > 0 }) millisDown(d) else 0L
        live = hls && CMTimeGetSeconds(d).isNaN()
        if (audioOnly) {
            disableVideo(i)
            width = 0
            height = 0
            reportedWidth = 0
            reportedHeight = 0
            videoTrack = null
            frameDurationS = 0.0
        }
        val hasVideo = video != null && !audioOnly
        listener.onReady(
            MediaInfo(
                durationMs = durationMs,
                width = width,
                height = height,
                hasVideo = hasVideo,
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
        tracks.prepare(i, hasVideo, videoTrack, audioTrack)
        tracks.report(i, videoSize())
        if (effectsWanted) installEffects(i)
    }

    /** The first track of [type]: the item's for HLS (those of the variant playing), else the asset's. */
    private fun firstTrack(
        i: AVPlayerItem,
        type: String?,
        hls: Boolean,
    ): AVAssetTrack? =
        if (hls) {
            i.tracks.firstNotNullOfOrNull {
                (it as? AVPlayerItemTrack)?.assetTrack?.takeIf { t ->
                    t.mediaType == type
                }
            }
        } else {
            i.asset.tracksWithMediaType(type ?: "").firstOrNull() as? AVAssetTrack
        }

    // An audio player: the picture is never decoded, the item's video tracks are off.
    private fun disableVideo(i: AVPlayerItem) {
        i.tracks.forEach { t ->
            (t as? AVPlayerItemTrack)?.let { if (it.assetTrack?.mediaType == AVMediaTypeVideo) it.enabled = false }
        }
    }

    // The tap on the audio track, once: AVFoundation applies an audio mix to files only.
    private fun installEffects(i: AVPlayerItem) {
        if (effectsInstalled || tracks.isStream) return
        val track = audioTrack ?: return
        i.audioMix = effects.mix(track) ?: return
        effectsInstalled = true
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
            // A key-frame seek lands on the closest key frame: its own time is the position.
            val target =
                (if (closestSync) videoTrack?.let { closestKeyFrameMs(it, positionMs) } else null) ?: positionMs
            cachedPosition.value = target
            // Zero tolerance: the frame containing the target (or the key frame chosen above).
            p.seekToTime(
                CMTimeMake(target, MILLIS_SCALE),
                zeroTolerance(),
                zeroTolerance(),
            ) { finished ->
                // A newer seek cancels this one (finished = false): only the latest is answered.
                if (finished) {
                    onMain {
                        if (token == seekToken) {
                            item?.let { tracks.refreshCues(it) }
                            listener.onSeekCompleted(target)
                        }
                    }
                }
            }
        }
    }

    override fun setSeekMode(mode: SeekMode) = command { closestSync = mode == SeekMode.CLOSEST_SYNC }

    override val seeksToKeyFrames: Boolean get() = true

    override fun setPreservesPitch(preserves: Boolean) =
        command {
            preservesPitch = preserves
            item?.audioTimePitchAlgorithm = pitchAlgorithm(preserves)
        }

    override fun setAudioEffects(
        loudnessGainDb: Float,
        bands: List<EqualizerBand>,
    ) {
        // Taken by the tap from its next buffer on.
        effects.set(loudnessGainDb, bands)
        command {
            effectsWanted = true
            val i = item
            if (ready && i != null) installEffects(i)
        }
    }

    override val outputLevelDb: Float? get() = effects.levelDb.takeIf { effectsInstalled && !it.isNaN() }

    override fun selectTrack(id: String) = command { item?.let { tracks.select(it, id, videoSize()) } }

    override fun clearTrackSelection(type: TrackType) = command { item?.let { tracks.clear(it, type, videoSize()) } }

    override val seekableMs: LongRange?
        get() {
            val start = seekableStart.value
            val end = seekableEnd.value
            return if (start >= 0 && end > start) start..end else null
        }

    override val stats: PlaybackStats
        get() {
            val frame = frameDurationS
            val shown = if (frame > 0.0) (playedMs.value / MILLIS / frame).toLong() + 1 else 0L
            return PlaybackStats(
                renderedFrames = shown,
                droppedFrames = dropped.value,
                bufferedAheadMs = bufferedAhead.value,
            )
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
                selectionObserver?.let { center.removeObserver(it) }
                metadataOutput?.setDelegate(null, null)
                tracks.release()
                item?.audioMix = null
                rangesObserver?.let { item?.removeObserver(it, forKeyPath = "loadedTimeRanges") }
                rangesObserver = null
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

    internal companion object {
        const val MILLIS = 1000.0
        const val MILLIS_SCALE = 1000
        const val POSITION_INTERVAL_MS = 50L
        const val END_EPSILON_S = 0.05
        const val FRAME_EPSILON = 1e-6

        /** A gap between two position ticks counted as played at most: a stall or a seek is not. */
        const val MAX_TICK_GAP_MS = 200L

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

internal fun configureAudioSession(audioMode: AudioMode) {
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

private fun pitchAlgorithm(preserves: Boolean): String? =
    if (preserves) AVAudioTimePitchAlgorithmSpectral else AVAudioTimePitchAlgorithmVarispeed

/**
 * The key frame closest to [targetMs] on [track], in ms, or null when the track cannot tell (an
 * HLS stream, iOS before 16). AVFoundation lands exactly on any target, whatever the tolerance.
 */
private fun closestKeyFrameMs(
    track: AVAssetTrack,
    targetMs: Long,
): Long? {
    if (!NSProcessInfo.processInfo.isOperatingSystemAtLeastVersion(cValue { majorVersion = SAMPLE_CURSOR_IOS })) {
        return null
    }
    if (!track.canProvideSampleCursors) return null
    val at = track.makeSampleCursorWithPresentationTimeStamp(CMTimeMake(targetMs, MS_TIMESCALE)) ?: return null
    val before = nearestSync(at.copy() as AVSampleCursor, -1, fromCurrent = true)
    val after = nearestSync(at.copy() as AVSampleCursor, 1, fromCurrent = false)
    val t = targetMs / MS_PER_S
    val key =
        when {
            before == null -> after
            after == null -> before
            t - before <= after - t -> before
            else -> after
        } ?: return null
    return kotlin.math.round(key * MS_PER_S).toLong()
}

/** The first full-sync sample stepping [step] in decode order from [cursor] (itself first if [fromCurrent]), in s. */
private fun nearestSync(
    cursor: AVSampleCursor,
    step: Long,
    fromCurrent: Boolean,
): Double? {
    var moved = fromCurrent || cursor.stepInDecodeOrderByCount(step) == step
    var walked = 0
    while (moved && walked++ < KEY_FRAME_SEARCH_LIMIT) {
        if (cursor.currentSampleSyncInfo.useContents { sampleIsFullSync }) {
            return CMTimeGetSeconds(cursor.presentationTimeStamp)
        }
        moved = cursor.stepInDecodeOrderByCount(step) == step
    }
    return null
}

/** What the surface shows of a video track. */
private class VideoShape(
    val width: Int,
    val height: Int,
    val frameRate: Float?,
    val frameDurationS: Double,
    val rotated: Boolean,
)

/**
 * Displayed size: the stored size through the track's rotation (a "rotate 90" landscape track is a
 * portrait video); an HLS track may not know its size yet: the item does. The frame rate, else
 * the master playlist's FRAME-RATE ([variantRate]).
 */
private fun shapeOf(
    video: AVAssetTrack,
    item: AVPlayerItem,
    variantRate: Double?,
): VideoShape {
    val natural = if (video.naturalSize.isEmpty()) item.presentationSize else video.naturalSize
    val (width, height) =
        CGSizeApplyAffineTransform(natural, video.preferredTransform).useContents {
            abs(this.width).roundToInt() to abs(this.height).roundToInt()
        }
    val nominal = video.nominalFrameRate.takeIf { it > 0f }
    val minFrame = CMTimeGetSeconds(video.minFrameDuration)
    val frameDuration =
        when {
            minFrame.isFinite() && minFrame > 0 -> minFrame
            nominal != null -> 1.0 / nominal
            variantRate != null -> 1.0 / variantRate
            else -> 0.0
        }
    return VideoShape(
        width = width,
        height = height,
        frameRate = nominal ?: variantRate?.toFloat(),
        frameDurationS = frameDuration,
        rotated = video.preferredTransform.useContents { b != 0.0 || c != 0.0 },
    )
}

private const val MIME_OVERRIDE_IOS = 17L

/** The first iOS with `AVSampleCursor`. */
private const val SAMPLE_CURSOR_IOS = 16L

private const val MS_TIMESCALE = 1000
private const val MS_PER_S = 1000.0

/** The channel count and sample rate of [audio]'s first format, null where unknown. */
private fun audioFormatOf(audio: AVAssetTrack): Pair<Int?, Int?> {
    val description = audio.formatDescriptions.firstOrNull() ?: return null to null
    // An NSArray element is an Objective-C object here: bridged back to its CF reference.
    val format = CFBridgingRetain(description) ?: return null to null
    try {
        val asbd =
            CMAudioFormatDescriptionGetStreamBasicDescription(format.reinterpret())?.pointed ?: return null to null
        return asbd.mChannelsPerFrame.toInt().takeIf { it > 0 } to asbd.mSampleRate.roundToInt().takeIf { it > 0 }
    } finally {
        CFRelease(format)
    }
}

/** How many samples a key-frame search walks each way (a longer GOP seeks exactly). */
private const val KEY_FRAME_SEARCH_LIMIT = 1000

/** No tolerance on either side of a seek: the frame containing the target. */
private fun zeroTolerance(): CValue<CMTime> = CMTimeMake(0, 1)

private fun CValue<CGSize>.isEmpty(): Boolean = useContents { width <= 0.0 || height <= 0.0 }
