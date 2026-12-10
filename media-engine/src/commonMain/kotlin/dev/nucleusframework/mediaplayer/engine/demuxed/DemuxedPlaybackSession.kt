@file:Suppress("MagicNumber")

package dev.nucleusframework.mediaplayer.engine.demuxed

import dev.nucleusframework.mediaplayer.BufferedRange
import dev.nucleusframework.mediaplayer.CodecRemedy
import dev.nucleusframework.mediaplayer.EqualizerBand
import dev.nucleusframework.mediaplayer.MediaChapter
import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.MediaTrack
import dev.nucleusframework.mediaplayer.PlaybackStats
import dev.nucleusframework.mediaplayer.SeekMode
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.VideoFrame
import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.DemuxedSample
import dev.nucleusframework.mediaplayer.demux.DemuxedTrack
import dev.nucleusframework.mediaplayer.demux.Demuxer
import dev.nucleusframework.mediaplayer.demux.EOFException
import dev.nucleusframework.mediaplayer.demux.Format
import dev.nucleusframework.mediaplayer.demux.MimeTypes
import dev.nucleusframework.mediaplayer.demux.ParserException
import dev.nucleusframework.mediaplayer.demux.RandomAccessSource
import dev.nucleusframework.mediaplayer.demux.SeekMap
import dev.nucleusframework.mediaplayer.engine.MediaInfo
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.SessionListener
import dev.nucleusframework.mediaplayer.subtitle.SubtitleCue
import dev.nucleusframework.mediaplayer.util.TaggedLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.math.roundToLong

private val logger = TaggedLogger("DemuxedPlayback")

/** Why a source could not be opened, as the player reports it. */
internal class SourceException(
    val kind: SessionErrorKind,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * A [PlaybackSession] for the containers the OS player refuses (Matroska / WebM, Ogg, FLV): the
 * media is demuxed here by the Media3 extractors ported to common code ([Demuxer]), and its
 * samples are decoded, played and shown by the platform's [SampleRenderer] (VideoToolbox,
 * AudioToolbox and an `AVSampleBufferRenderSynchronizer` on Apple platforms).
 *
 * Two coroutines: a reader on [ioDispatcher] (blocking reads, demuxing, seeks of the demuxer) and
 * a control loop on a serial context of its own, which owns every other piece of state, schedules
 * the samples into the decoders, presents frames against the renderer's clock and answers the
 * player's commands. They talk through channels; each seek starts a new generation and whatever
 * the previous one still produces is dropped.
 *
 * Exact seeks: the reader restarts at the seek point (a key frame) before the target; every video
 * sample from there is decoded, and the frame shown is the one with the greatest presentation time
 * not after the target (the frame whose interval contains it). Paused, that frame stays; playing,
 * the clock starts at the target once the sound is queued.
 */
@Suppress("TooManyFunctions", "LargeClass")
internal class DemuxedPlaybackSession(
    private val item: MediaItem,
    private val listener: SessionListener,
    private val audioOnly: Boolean,
    /** Opens the item's bytes; blocking, throws [SourceException]. */
    private val openSource: (MediaItem) -> RandomAccessSource,
    rendererFactory: (SampleRendererListener) -> SampleRenderer,
    ioDispatcher: CoroutineDispatcher,
    override val videoOutput: Any?,
    /** Where `NUCLEUS_MEDIA_TRACE=1` sends the session's events, or null. */
    private val trace: ((String) -> Unit)? = null,
    /** What the user can install for a codec the renderer lacks (its [codecName]), best first. */
    private val codecRemedies: (String) -> List<CodecRemedy> = { emptyList() },
) : PlaybackSession {
    private inline fun trace(message: () -> String) {
        trace?.invoke("[demuxed] ${message()}")
    }

    private val scope = CoroutineScope(SupervisorJob())
    private val control = Dispatchers.Default.limitedParallelism(1)
    private val commands = Channel<() -> Unit>(Channel.UNLIMITED)

    // Wakes the control loop. Its waits time out, and a receive cancelled by a timeout may drop
    // the element it already took: only this signal is waited on, the commands are taken with
    // tryReceive, so a timeout never loses one.
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val readerItems = Channel<ReaderItem>(READER_CHANNEL)
    private val seekRequests = Channel<SeekRequest>(Channel.CONFLATED)
    private val decoded = Channel<Decoded>(Channel.UNLIMITED)

    private val renderer: SampleRenderer =
        rendererFactory(
            object : SampleRendererListener {
                override fun onFrameDecoded(
                    frame: Any,
                    presentationUs: Long,
                    token: Long,
                ) {
                    if (decoded.trySend(Decoded(frame, presentationUs, token, null)).isFailure) releaseLate(frame)
                }

                override fun onDecodeFailed(
                    token: Long,
                    message: String,
                ) {
                    decoded.trySend(Decoded(null, 0, token, message))
                }
            },
        )

    @Volatile private var released = false

    @Volatile private var source: RandomAccessSource? = null

    // Read by the player from its own context.
    @Volatile private var positionUsShared = 0L

    @Volatile private var displayedUsShared = -1L

    @Volatile private var rendered = 0L

    @Volatile private var dropped = 0L

    @Volatile private var bufferedAheadUs = 0L

    @Volatile private var bufferedSpan: LongRange? = null

    @Volatile private var levelDb: Float? = null

    // ---- Control state (control context only) ----
    private var failed = false
    private var opened = false // the reader prepared the demuxer; ready once the first sample came
    private var ready = false
    private var pendingInfo: MediaInfo? = null
    private var durationUs = 0L
    private var allTracks: List<DemuxedTrack> = emptyList()
    private var videoTrack: DemuxedTrack? = null
    private var audioTrack: DemuxedTrack? = null
    private var defaultAudioTrack: DemuxedTrack? = null

    /** Audio tracks the renderer cannot decode: listed, unsupported. */
    private val refusedAudio = HashSet<Int>()
    private var chapters: List<MediaChapter> = emptyList()
    private var seekMap: SeekMap? = null
    private var seekMode = SeekMode.EXACT
    private var textTrack: DemuxedTrack? = null
    private var videoConfigured = false
    private var videoCodec: VideoCodec? = null
    private var generation = 0L
    private val videoQueue = ArrayDeque<DemuxedSample>()
    private val audioQueue = ArrayDeque<DemuxedSample>()
    private var readerEnded = false
    private var needKeyFrame = true
    private var inFlight = 0

    /**
     * How many samples the decoder holds before it gives a frame back, learnt from the first
     * output: Microsoft's MPEG-2 decoder keeps more than [MAX_FRAMES], so the cap on samples in
     * flight grows by it (else the session waits for a frame the decoder waits for input to make).
     */
    private var decoderDepth = 0
    private val frames = ArrayList<Frame>() // decoded, not shown yet, by presentation time
    private var seek: SeekState? = null
    private var playing = false
    private var rate = 1f
    private var clockRunning = false
    private var ended = false
    private var audioQueuedUntilUs = 0L
    private var lastAudioPtsUs = C.TIME_UNSET
    private var audioPacketUs = 0L
    private var maxReadUs = 0L
    private var spanStartUs = 0L
    private var frameDurationUs = 0L
    private val firstVideoTimes = ArrayList<Long>()
    private var cues: List<Cue> = emptyList()
    private var shownCues: List<SubtitleCue> = emptyList()
    private var textDecoder: DemuxedText? = null
    private val captions = ClosedCaptions()
    private var captionChannel: ClosedCaptions.Channel? = null
    private var offeredChannels = 0
    private var lastSeekProgressAt = 0L
    private var ticks = 0L

    init {
        scope.launch(ioDispatcher) { readLoop() }
        scope.launch(control) { controlLoop() }
    }

    // ---- PlaybackSession ----

    override fun play() =
        post {
            playing = true
            maybeStartClock()
        }

    override fun pause() =
        post {
            playing = false
            stopClock()
        }

    override fun seekTo(positionMs: Long) =
        post {
            val target = positionMs * US_PER_MS
            // A key-frame seek is an exact seek to the key frame closest to the target, which
            // decodes that frame only.
            val keyFrame =
                if (seekMode == SeekMode.CLOSEST_SYNC &&
                    videoTrack != null
                ) {
                    closestKeyFrameUs(target)
                } else {
                    null
                }
            beginSeek(keyFrame ?: target, report = true)
        }

    override fun setSeekMode(mode: SeekMode) = post { seekMode = mode }

    override val seeksToKeyFrames: Boolean get() = true

    /** The indexed key frame closest to [timeUs], from the container's seek map; null when none. */
    private fun closestKeyFrameUs(timeUs: Long): Long? {
        val map = seekMap?.takeIf { it.isSeekable } ?: return null
        val points = map.getSeekPoints(timeUs)
        val before = points.first.timeUs
        val after = points.second.timeUs
        val best = if (after > timeUs && after - timeUs < timeUs - before) after else before
        return best.takeIf { durationUs <= 0 || it <= durationUs }?.let(::snap)
    }

    override suspend fun captureFrame(): VideoFrame? = if (released) null else renderer.captureFrame()

    override fun setVolume(volume: Float) = post { renderer.setVolume(volume) }

    override fun setRate(rate: Float) =
        post {
            this.rate = rate
            if (clockRunning) renderer.setClock(renderer.clockUs, rate)
        }

    override fun setPreservesPitch(preserves: Boolean) = post { renderer.setPreservesPitch(preserves) }

    override fun setAudioEffects(
        loudnessGainDb: Float,
        bands: List<EqualizerBand>,
    ) = post { renderer.setAudioEffects(loudnessGainDb, bands) }

    override val outputLevelDb: Float? get() = levelDb

    override fun selectTrack(id: String) =
        post {
            ClosedCaptions.Channel.entries.firstOrNull { captionTrackId(it) == id }?.let {
                selectCaptions(it)
                reportTracks()
                return@post
            }
            val track = allTracks.firstOrNull { trackId(it) == id } ?: return@post
            when (track.type) {
                C.TRACK_TYPE_AUDIO -> if (track != audioTrack) switchAudio(track)
                C.TRACK_TYPE_TEXT ->
                    if (track != textTrack) {
                        textTrack = track
                        textDecoder = DemuxedText(track.format!!)
                        captionChannel = null
                        resync()
                    }
                else -> Unit // one video track: nothing to choose
            }
            reportTracks()
        }

    private fun selectCaptions(channel: ClosedCaptions.Channel) {
        textTrack = null
        textDecoder = null
        cues = emptyList()
        captionChannel = channel
        updateCues(force = true)
    }

    override fun clearTrackSelection(type: TrackType) =
        post {
            when (type) {
                TrackType.AUDIO -> defaultAudioTrack?.let { if (it != audioTrack) switchAudio(it) }
                TrackType.TEXT -> {
                    textTrack = null
                    textDecoder = null
                    captionChannel = null
                    cues = emptyList()
                    updateCues(force = true)
                }
                TrackType.VIDEO -> Unit
            }
            reportTracks()
        }

    override val positionMs: Long get() = positionUsShared / US_PER_MS

    override val displayedFrameMs: Long?
        get() = displayedUsShared.takeIf { it >= 0 }?.let { (it + US_PER_MS - 1) / US_PER_MS }

    override val bufferedRanges: List<BufferedRange>?
        get() = bufferedSpan?.let { listOf(BufferedRange(it.first / 1e6, it.last / 1e6)) } ?: emptyList()

    override val stats: PlaybackStats
        get() {
            val meter = source?.meter
            return PlaybackStats(
                rendered,
                dropped,
                bufferedAheadUs / US_PER_MS,
                meter?.bytesReceived ?: 0,
                meter?.bitsPerSecond ?: 0,
            )
        }

    override fun release() {
        if (released) return
        released = true
        // A read blocked on the network returns once its source is closed.
        runCatching { source?.close() }
        val job = scope.coroutineContext[kotlinx.coroutines.Job]
        scope.cancel()
        job?.invokeOnCompletion {
            // Nothing runs on the control context any more: free the frames, then the renderer.
            runCatching { renderer.flushVideo() }
            drainDecodedForRelease()
            frames.forEach { runCatching { renderer.releaseFrame(it.handle) } }
            frames.clear()
            runCatching { renderer.release() }
            drainDecodedForRelease()
        }
    }

    private fun drainDecodedForRelease() {
        while (true) {
            val d = decoded.tryReceive().getOrNull() ?: break
            d.frame?.let { runCatching { renderer.releaseFrame(it) } }
        }
    }

    private fun releaseLate(frame: Any) {
        runCatching { renderer.releaseFrame(frame) }
    }

    private fun post(block: () -> Unit) {
        if (released) return
        commands.trySend(block)
        wake.trySend(Unit)
    }

    // ---- Reader ----

    @Suppress("ThrowsCount", "TooGenericExceptionCaught")
    private suspend fun readLoop() {
        val demuxer: Demuxer
        try {
            val opened = openSource(item)
            source = opened
            if (released) return opened.close()
            demuxer =
                Demuxer.create(opened)
                    ?: throw SourceException(
                        SessionErrorKind.Source,
                        "Not a Matroska, WebM, Ogg or FLV file: ${item.uri}",
                    )
            demuxer.prepare()
            readerItems.send(
                ReaderItem.Prepared(
                    demuxer.tracks.values.toList(),
                    demuxer.seekMap?.durationUs ?: C.TIME_UNSET,
                    demuxer.seekMap,
                    demuxer.chapters,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            readerItems.trySend(failure(e))
            return
        }
        try {
            var gen = 0L
            while (scope.isActive) {
                seekRequests.tryReceive().getOrNull()?.let {
                    gen = it.generation
                    demuxer.seekTo(it.timeUs)
                }
                val sample = demuxer.readSample()
                if (sample == null) {
                    readerItems.send(ReaderItem.End(gen))
                    val request = seekRequests.receive()
                    gen = request.generation
                    demuxer.seekTo(request.timeUs)
                    continue
                }
                readerItems.send(ReaderItem.Sample(gen, sample))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!released) readerItems.trySend(failure(e))
        } finally {
            runCatching { demuxer.release() }
        }
    }

    private fun failure(e: Exception): ReaderItem.Failed =
        when (e) {
            is SourceException -> ReaderItem.Failed(e.kind, e.message ?: "cannot open ${item.uri}")
            is ParserException, is EOFException ->
                ReaderItem.Failed(SessionErrorKind.Source, "Unreadable media: ${e.message ?: e::class.simpleName}")
            else -> ReaderItem.Failed(SessionErrorKind.Network, "Read failed: ${e.message ?: e::class.simpleName}")
        }

    // ---- Control loop ----

    @Suppress("LoopWithTooManyJumpStatements")
    private suspend fun controlLoop() {
        try {
            while (scope.isActive && !released) {
                withTimeoutOrNull(TICK_MS) { wake.receive() }
                while (true) (commands.tryReceive().getOrNull() ?: break).invoke()
                if (failed) continue
                drainReader()
                drainDecoded()
                if (!ready) continue
                feed()
                present()
                if (++ticks % STATS_EVERY_TICKS == 0L) updateStats()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            logger.e { "control loop failed: $e" }
            fail(SessionErrorKind.Unknown, e.message ?: e::class.simpleName.orEmpty(), null)
        }
    }

    private fun drainReader() {
        while (wantsSamples()) {
            when (val next = readerItems.tryReceive().getOrNull() ?: return) {
                is ReaderItem.Prepared -> prepared(next)
                is ReaderItem.Failed -> fail(next.kind, next.message, null)
                is ReaderItem.End ->
                    if (!ready) {
                        fail(SessionErrorKind.Source, "No media data in ${item.uri}", null)
                    } else if (next.generation == generation) {
                        endOfStream()
                    }
                is ReaderItem.Sample -> if (next.generation == generation) route(next.sample)
            }
            if (failed) return
        }
    }

    private fun wantsSamples(): Boolean {
        if (!ready) return true
        if (readerEnded) return false
        val video = videoTrack?.let { videoQueue.size < VIDEO_QUEUE } ?: true
        val audio = audioTrack?.let { audioQueueSpanUs() < AUDIO_QUEUE_US } ?: true
        val starving = (videoTrack != null && videoQueue.isEmpty()) || (audioTrack != null && audioQueue.isEmpty())
        return (video && audio) || (starving && videoQueue.size + audioQueue.size < HARD_QUEUE)
    }

    private fun audioQueueSpanUs(): Long =
        if (audioQueue.size <
            2
        ) {
            0
        } else {
            audioQueue.last().timeUs - audioQueue.first().timeUs
        }

    private fun prepared(info: ReaderItem.Prepared) {
        allTracks = info.tracks.filter { it.format != null }
        durationUs = info.durationUs.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L
        seekMap = info.seekMap
        chapters =
            info.chapters.map { c ->
                val end = c.endUs.takeIf { it != C.TIME_UNSET } ?: durationUs
                MediaChapter(c.title, c.startUs / US_PER_MS, maxOf(c.startUs, end) / US_PER_MS)
            }
        if (!audioOnly) videoTrack = allTracks.firstOrNull { it.type == C.TRACK_TYPE_VIDEO }
        val audios = allTracks.filter { it.type == C.TRACK_TYPE_AUDIO }
        val firstRefusal = chooseAudio(audios)
        defaultAudioTrack = audioTrack
        if (audioTrack == null && audios.isNotEmpty()) {
            val codec = codecName(audios.first().format!!.sampleMimeType)
            if (videoTrack == null) return fail(SessionErrorKind.Codec, "Cannot decode the audio: $firstRefusal", codec)
            logger.w { "playing without sound: $firstRefusal" }
        }
        val video = videoTrack
        if (video != null) {
            val codec =
                videoCodecOf(video.format!!)
                    ?: return fail(
                        SessionErrorKind.Codec,
                        "Unsupported video ${video.format!!.sampleMimeType}",
                        codecName(video.format!!.sampleMimeType),
                    )
            videoCodec = codec
        }
        if (videoTrack == null &&
            audioTrack == null
        ) {
            return fail(SessionErrorKind.Source, "No playable track in ${item.uri}", null)
        }
        opened = true
        // Opened at the start: the reader's first generation already reads from there.
        seek = SeekState(0, report = false)
        lastSeekProgressAt = nowMs()
        spanStartUs = 0
        val vf = videoTrack?.format
        val af = audioTrack?.format
        val (w, h) = vf?.let { displaySize(it) } ?: (0 to 0)
        pendingInfo =
            MediaInfo(
                durationMs = (durationUs + US_PER_MS - 1) / US_PER_MS,
                width = w,
                height = h,
                hasVideo = vf != null,
                hasAudio = af != null,
                mimeType = containerMime(),
                bitrate = source?.length?.takeIf { it > 0 && durationUs > 0 }?.let { it * 8 * 1_000_000 / durationUs },
                frameRate = vf?.frameRate?.takeIf { it > 0 },
                audioChannels = af?.channelCount?.takeIf { it > 0 },
                audioSampleRate = af?.sampleRate?.takeIf { it > 0 },
            )
    }

    /**
     * Picks the audio track: the default one first, then the others, the first the renderer takes
     * playing. The ones it refuses are listed as unsupported, so the app can say why the sound is
     * missing. Returns the first refusal.
     */
    private fun chooseAudio(audios: List<DemuxedTrack>): String? {
        val candidates =
            audios.sortedByDescending { it.format!!.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0 }
        var firstRefusal: String? = null
        for (audio in candidates) {
            val config = DemuxedTracks.audioConfig(audio.format!!)
            // configureAudio answers null when the renderer takes the track.
            val refused =
                when (config) {
                    null -> "unsupported audio ${audio.format!!.sampleMimeType}"
                    else -> renderer.configureAudio(config)
                }
            if (refused == null) {
                audioTrack = audio
                break
            }
            refusedAudio += audio.id
            firstRefusal = firstRefusal ?: refused
        }
        return firstRefusal
    }

    /** The first sample of a track to play arrived: the media is readable, it is ready. */
    private fun becomeReady() {
        if (ready || !opened) return
        ready = true
        pendingInfo?.let(listener::onReady)
        pendingInfo = null
        reportTracks()
        if (chapters.isNotEmpty()) listener.onChapters(chapters)
    }

    private fun containerMime(): String? =
        allTracks.firstNotNullOfOrNull { it.format?.containerMimeType }
            ?: when {
                item.uri.endsWith(".webm", true) -> MimeTypes.VIDEO_WEBM
                item.uri.endsWith(".flv", true) -> MimeTypes.VIDEO_FLV
                item.uri.endsWith(
                    ".ogg",
                    true,
                ) ||
                    item.uri.endsWith(".oga", true) ||
                    item.uri.endsWith(".opus", true) -> MimeTypes.AUDIO_OGG
                else -> MimeTypes.VIDEO_MATROSKA
            }

    private fun displaySize(format: Format): Pair<Int, Int> {
        val w =
            (
                format.width *
                    format.pixelWidthHeightRatio
                        .takeIf {
                            it > 0f && format.width > 0
                        }.let { it ?: 1f }
            ).roundToLong().toInt()
        val h = format.height
        return if (format.rotationDegrees % 180 == 90) h to w else w to h
    }

    private fun videoCodecOf(format: Format): VideoCodec? =
        when (format.sampleMimeType) {
            MimeTypes.VIDEO_H264 -> VideoCodec.H264
            MimeTypes.VIDEO_H265 -> VideoCodec.HEVC
            MimeTypes.VIDEO_VP8 -> VideoCodec.VP8
            MimeTypes.VIDEO_VP9 -> VideoCodec.VP9
            MimeTypes.VIDEO_AV1 -> VideoCodec.AV1
            MimeTypes.VIDEO_MP4V -> VideoCodec.MPEG4
            MimeTypes.VIDEO_MPEG2 -> VideoCodec.MPEG2
            MimeTypes.VIDEO_VC1 -> VideoCodec.VC1
            MimeTypes.VIDEO_WMV3 -> VideoCodec.WMV3
            else -> null
        }

    private fun route(sample: DemuxedSample) {
        if (!opened) return
        if (!ready) {
            // Ready once the decoders took the media: with video, at its first key frame (its
            // configuration may live there), so a codec the platform lacks fails before ready.
            val video = videoTrack
            if (video == null) {
                if (sample.trackId == audioTrack?.id) becomeReady()
            } else if (sample.trackId == video.id && sample.isKeyFrame) {
                if (!configureVideo(video, sample)) return
                becomeReady()
            }
        }
        maxReadUs = maxOf(maxReadUs, sample.timeUs)
        when (sample.trackId) {
            videoTrack?.id -> {
                if (firstVideoTimes.size < FRAME_RATE_SAMPLES) firstVideoTimes += sample.timeUs
                videoQueue.addLast(sample)
                if (videoCodec == VideoCodec.H264 || videoCodec == VideoCodec.HEVC) {
                    captions.onVideoSample(sample.data, snap(sample.timeUs), hevc = videoCodec == VideoCodec.HEVC)
                    if (captions.channels.size != offeredChannels) {
                        offeredChannels = captions.channels.size
                        reportTracks()
                    }
                }
            }
            audioTrack?.id -> audioQueue.addLast(sample)
            textTrack?.id -> addCue(sample)
        }
    }

    /** Sets the video decoder up from [keyFrame]; fails the session (`CodecError`) when it cannot. */
    private fun configureVideo(
        track: DemuxedTrack,
        keyFrame: DemuxedSample,
    ): Boolean {
        val config = DemuxedTracks.videoConfig(track.format!!, keyFrame.data)
        val refused =
            if (config ==
                null
            ) {
                "unsupported video ${track.format!!.sampleMimeType}"
            } else {
                renderer.configureVideo(config)
            }
        if (refused != null) {
            fail(SessionErrorKind.Codec, "Cannot decode the video: $refused", codecName(track.format!!.sampleMimeType))
            return false
        }
        videoConfigured = true
        return true
    }

    private fun addCue(sample: DemuxedSample) {
        val decoder = textDecoder ?: return
        val (end, cue) = decoder.decode(sample.data, sample.timeUs) ?: (null to null)
        if (decoder.samplesEndPrevious) {
            for (open in cues) {
                if (open.startUs < sample.timeUs &&
                    open.endUs > sample.timeUs
                ) {
                    open.endUs = sample.timeUs
                }
            }
        }
        if (end == null || cue == null) return
        if (cues.none { it.startUs == sample.timeUs && it.cue == cue }) cues = cues + Cue(sample.timeUs, end, cue)
    }

    private fun endOfStream() {
        trace { "reader ended gen=$generation" }
        readerEnded = true
        if (durationUs <= 0) {
            // No duration in the container: the end is where the samples end.
            val lastVideo = videoQueue.lastOrNull()?.timeUs?.plus(frameDurationUs) ?: 0
            durationUs = maxOf(maxReadUs, lastVideo)
        }
    }

    // ---- Decoding ----

    private fun feed() {
        feedVideo()
        feedAudio()
    }

    /** The frame duration of a constant-rate track; containers that store milliseconds round frame starts. */
    private fun estimateFrameDuration() {
        if (frameDurationUs > 0) return
        videoTrack?.format?.frameRate?.takeIf { it > 0f }?.let {
            frameDurationUs = (1e6 / it).roundToLong()
            return
        }
        if (firstVideoTimes.size < FRAME_RATE_SAMPLES && !readerEnded) return
        val sorted = firstVideoTimes.sorted()
        if (sorted.size >= 2) frameDurationUs = (sorted.last() - sorted.first()) / (sorted.size - 1)
    }

    /** [timeUs] on the frame grid when the container rounded it (to the millisecond); as is otherwise. */
    private fun snap(timeUs: Long): Long {
        val d = frameDurationUs
        if (d <= 0) return timeUs
        val n = (timeUs.toDouble() / d).roundToLong()
        // The exact start of frame n of a rate whose duration is not a whole number of microseconds.
        val rate =
            videoTrack
                ?.format
                ?.frameRate
                ?.takeIf { it > 0f }
                ?.toDouble() ?: (1e6 / d)
        val exact = (n * 1e6 / rate).roundToLong()
        return if (abs(exact - timeUs) <= SNAP_TOLERANCE_US) exact else timeUs
    }

    @Suppress("CyclomaticComplexMethod")
    private fun feedVideo() {
        val track = videoTrack ?: return
        estimateFrameDuration()
        if (frameDurationUs == 0L && !readerEnded && videoQueue.size < FRAME_RATE_SAMPLES) return
        while (videoQueue.isNotEmpty()) {
            val s = seek
            val collecting = s != null && s.collecting
            // Nothing back yet: feed on (up to a bound) until the decoder shows how deep it is.
            val probing = frames.isEmpty() && inFlight < MAX_DECODER_DEPTH
            if (!collecting && !probing && frames.size + maxOf(0, inFlight - decoderDepth) >= MAX_FRAMES) return
            val sample = videoQueue.removeFirst()
            if (needKeyFrame) {
                if (!sample.isKeyFrame) {
                    trace { "skip non-key video ${sample.timeUs}" }
                    continue
                }
                needKeyFrame = false
                trace { "first key frame gen=$generation at ${sample.timeUs}" }
            }
            if (!videoConfigured && !configureVideo(track, sample)) return
            val pts = snap(sample.timeUs)
            if (s != null && s.collecting) {
                if (pts <= s.targetUs) {
                    s.bestUs = maxOf(s.bestUs, pts)
                    while (frames.isNotEmpty() && frames[0].presentationUs < s.bestUs) {
                        renderer.releaseFrame(frames.removeAt(0).handle)
                    }
                } else {
                    s.beyond++
                    if (s.beyond >= REORDER_MARGIN) s.collecting = false
                }
            }
            val data =
                when (videoCodec) {
                    VideoCodec.H264, VideoCodec.HEVC -> DemuxedTracks.toLengthPrefixed(sample.data)
                    else -> sample.data
                }
            inFlight++
            renderer.decodeVideo(data, pts, sample.isKeyFrame, generation)
        }
        val s = seek
        if (s != null && s.collecting && readerEnded) s.collecting = false
    }

    private fun feedAudio() {
        if (audioTrack == null) return
        val clock = if (clockRunning) renderer.clockUs else positionUsShared
        val s = seek
        while (audioQueue.isNotEmpty() && audioQueuedUntilUs - clock < AUDIO_AHEAD_US) {
            val sample = audioQueue.removeFirst()
            if (lastAudioPtsUs != C.TIME_UNSET && sample.timeUs > lastAudioPtsUs) {
                audioPacketUs = sample.timeUs - lastAudioPtsUs
            }
            lastAudioPtsUs = sample.timeUs
            // Sound wholly before a seek's target is not played.
            if (s != null && sample.timeUs + maxOf(audioPacketUs, AUDIO_PACKET_GUESS_US) <= s.targetUs) continue
            renderer.queueAudio(sample.data, sample.timeUs)
            audioQueuedUntilUs = sample.timeUs + maxOf(audioPacketUs, AUDIO_PACKET_GUESS_US)
        }
    }

    @Suppress("LoopWithTooManyJumpStatements")
    private fun drainDecoded() {
        while (true) {
            val d = decoded.tryReceive().getOrNull() ?: return
            if (d.token != generation) {
                d.frame?.let { renderer.releaseFrame(it) }
                continue
            }
            if (frames.isEmpty()) decoderDepth = maxOf(decoderDepth, minOf(inFlight - 1, MAX_DECODER_DEPTH))
            inFlight = maxOf(0, inFlight - 1)
            val frame = d.frame
            if (frame == null) {
                logger.w { "decode failed: ${d.error}" }
                trace { "decode failed gen=$generation: ${d.error}" }
                dropped++
                continue
            }
            // A frame before the best candidate of a seek can no longer be the one it shows.
            val s = seek
            if (s != null && s.bestUs != NO_FRAME && d.presentationUs < s.bestUs) {
                renderer.releaseFrame(frame)
                continue
            }
            val at =
                frames.indexOfFirst { it.presentationUs > d.presentationUs }.let {
                    if (it <
                        0
                    ) {
                        frames.size
                    } else {
                        it
                    }
                }
            frames.add(at, Frame(frame, d.presentationUs))
        }
    }

    // ---- Seeks ----

    private fun beginSeek(
        targetUs: Long,
        report: Boolean,
    ) {
        if (!ready || failed) return
        generation++
        seekRequests.trySend(SeekRequest(generation, targetUs))
        videoQueue.clear()
        audioQueue.clear()
        // Items of the previous generation are dropped as they come.
        if (videoConfigured) renderer.flushVideo()
        drainDecoded()
        frames.forEach { renderer.releaseFrame(it.handle) }
        frames.clear()
        inFlight = 0
        if (audioTrack != null) renderer.flushAudio()
        audioQueuedUntilUs = 0
        lastAudioPtsUs = C.TIME_UNSET
        readerEnded = false
        needKeyFrame = true
        ended = false
        clockRunning = false
        renderer.setClock(targetUs, 0f)
        positionUsShared = targetUs
        spanStartUs = targetUs
        maxReadUs = targetUs
        cues = emptyList()
        captions.flush()
        updateCues(force = false)
        // A newer seek replaces one in flight; a reported one stays reported.
        val reportIt = report || seek?.report == true
        seek = SeekState(targetUs, reportIt)
        lastSeekProgressAt = nowMs()
        trace { "seek gen=$generation target=$targetUs report=$reportIt" }
    }

    /** Re-reads from where playback is (a track change). */
    private fun resync() {
        val at = if (clockRunning) renderer.clockUs else positionUsShared
        beginSeek(at, report = false)
    }

    private fun switchAudio(track: DemuxedTrack) {
        if (track.id in refusedAudio) return
        val config = DemuxedTracks.audioConfig(track.format!!)
        if (config == null) {
            refusedAudio += track.id
            return
        }
        renderer.flushAudio()
        if (renderer.configureAudio(config) != null) {
            refusedAudio += track.id
            // The renderer was flushed: the track that played goes on.
            audioTrack?.format?.let(DemuxedTracks::audioConfig)?.let(renderer::configureAudio)
            return
        }
        audioTrack = track
        resync()
    }

    // ---- Presentation ----

    private fun present() {
        val s = seek
        if (s != null) {
            landSeek(s)
            return
        }
        if (ended) return
        maybeStartClock()
        if (!clockRunning) return
        val now = renderer.clockUs
        positionUsShared = minOf(now, durationUs.takeIf { it > 0 } ?: now)
        while (frames.size >= 2 && frames[1].presentationUs <= now) {
            renderer.releaseFrame(frames.removeAt(0).handle)
            dropped++
        }
        val next = frames.firstOrNull()
        if (next != null && next.presentationUs <= now) show(frames.removeAt(0))
        updateCues(force = false)
        val drained = videoQueue.isEmpty() && audioQueue.isEmpty() && frames.isEmpty() && inFlight == 0
        if (readerEnded && drained && now >= durationUs) {
            ended = true
            clockRunning = false
            renderer.setClock(durationUs, 0f)
            positionUsShared = durationUs
            listener.onEnded()
        }
    }

    private fun landSeek(s: SeekState) {
        val target = s.targetUs

        if (videoTrack != null) {
            if (s.collecting && nowMs() - lastSeekProgressAt < SEEK_TIMEOUT_MS) return
            val wanted = if (s.bestUs != NO_FRAME) s.bestUs else frames.firstOrNull()?.presentationUs
            val match = frames.firstOrNull { it.presentationUs == wanted }
            if (match == null) {
                val waiting = inFlight > 0 || (wanted == null && !readerEnded)
                if (waiting && nowMs() - lastSeekProgressAt < SEEK_TIMEOUT_MS) return
                // A frame the decoder did not produce: the closest one it did.
                val fallback = frames.lastOrNull { it.presentationUs <= target } ?: frames.firstOrNull()
                if (fallback == null && nowMs() - lastSeekProgressAt < SEEK_TIMEOUT_MS) return
                trace {
                    "seek fallback target=$target best=${s.bestUs} inFlight=$inFlight " +
                        "frames=${frames.map { it.presentationUs }} queue=${videoQueue.size} ended=$readerEnded"
                }
                fallback?.let { landOn(it) }
            } else {
                trace { "seek lands on ${match.presentationUs} (target $target)" }
                landOn(match)
            }
        }
        seek = null
        positionUsShared = target
        if (s.report) listener.onSeekCompleted(target / US_PER_MS)
        updateCues(force = false)
        maybeStartClock()
    }

    private fun landOn(frame: Frame) {
        val index = frames.indexOf(frame)
        repeat(index) { renderer.releaseFrame(frames.removeAt(0).handle) }
        show(frames.removeAt(0))
    }

    private fun show(frame: Frame) {
        renderer.presentFrame(frame.handle)
        displayedUsShared = frame.presentationUs
        rendered++
    }

    /** Starts the clock where the position is, once the sound to play first is queued. */
    @Suppress("ComplexCondition")
    private fun maybeStartClock() {
        if (!playing || clockRunning || seek != null || !ready || failed) return
        if (ended) return
        val at = positionUsShared
        val audioReady =
            audioTrack == null ||
                audioQueuedUntilUs >= at + AUDIO_PRIME_US ||
                (readerEnded && audioQueue.isEmpty()) ||
                audioQueuedUntilUs >= durationUs
        if (!audioReady) {
            trace { "clock waits: queued=$audioQueuedUntilUs at=$at audioQueue=${audioQueue.size} ended=$readerEnded" }
            return
        }
        trace { "clock starts at $at" }
        renderer.setClock(at, rate)
        clockRunning = true
    }

    private fun stopClock() {
        if (!clockRunning) return
        val now = renderer.clockUs
        renderer.setClock(now, 0f)
        clockRunning = false
        positionUsShared = minOf(now, durationUs.takeIf { it > 0 } ?: now)
    }

    private fun updateCues(force: Boolean) {
        val now = positionUsShared
        // The decoders follow playback whether a caption track is shown or not.
        captions.advance(now)
        val channel = captionChannel
        if (textTrack == null && channel == null && !force) return
        val active =
            if (channel != null) {
                captions.cues(channel)
            } else {
                cues.filter { now >= it.startUs && now < it.endUs }.map { it.cue }
            }
        if (force || active != shownCues) {
            shownCues = active
            listener.onStyledCues(active)
        }
    }

    private fun updateStats() {
        val clock = positionUsShared
        val ahead = maxOf(videoQueue.lastOrNull()?.timeUs ?: 0, audioQueuedUntilUs, maxReadUs) - clock
        bufferedAheadUs = maxOf(0, ahead)
        bufferedSpan = if (ready) spanStartUs..maxOf(spanStartUs, maxReadUs) else null
        levelDb = renderer.outputLevelDb
    }

    private fun reportTracks() {
        listener.onTracks(
            allTracks.mapNotNull { t ->
                val f = t.format ?: return@mapNotNull null
                val type =
                    when (t.type) {
                        C.TRACK_TYPE_VIDEO -> TrackType.VIDEO
                        C.TRACK_TYPE_AUDIO -> TrackType.AUDIO
                        C.TRACK_TYPE_TEXT -> TrackType.TEXT
                        else -> return@mapNotNull null
                    }
                MediaTrack(
                    id = trackId(t),
                    type = type,
                    label = f.label,
                    language = f.language,
                    width = f.width.coerceAtLeast(0),
                    height = f.height.coerceAtLeast(0),
                    bitrate = f.averageBitrate.coerceAtLeast(0),
                    selected = t == videoTrack || t == audioTrack || t == textTrack,
                    codec = codecName(f.sampleMimeType),
                    isSupported =
                        when (t.type) {
                            C.TRACK_TYPE_AUDIO -> t.id !in refusedAudio && DemuxedTracks.audioConfig(f) != null
                            C.TRACK_TYPE_VIDEO -> videoCodecOf(f) != null
                            else -> true
                        },
                )
            } +
                captions.channels.map { channel ->
                    MediaTrack(
                        id = captionTrackId(channel),
                        type = TrackType.TEXT,
                        label = if (channel == ClosedCaptions.Channel.CEA608) "CC1" else "CEA-708",
                        selected = channel == captionChannel,
                    )
                },
        )
    }

    private fun captionTrackId(channel: ClosedCaptions.Channel): String =
        if (channel == ClosedCaptions.Channel.CEA608) "t:cc1" else "t:cea708-1"

    private fun trackId(track: DemuxedTrack): String =
        when (track.type) {
            C.TRACK_TYPE_VIDEO -> "v:${track.id}"
            C.TRACK_TYPE_AUDIO -> "a:${track.id}"
            else -> "t:${track.id}"
        }

    private fun fail(
        kind: SessionErrorKind,
        message: String,
        codec: String?,
    ) {
        if (failed || released) return
        failed = true
        clockRunning = false
        runCatching { renderer.setClock(positionUsShared, 0f) }
        if (kind == SessionErrorKind.Codec) {
            listener.onCodecError(message, codec, codec?.let(codecRemedies).orEmpty())
        } else {
            listener.onError(kind, message)
        }
    }

    private fun nowMs(): Long =
        kotlin.time.TimeSource.Monotonic
            .markNow()
            .let { mark -> (mark - START).inWholeMilliseconds }

    private class Frame(
        val handle: Any,
        val presentationUs: Long,
    )

    private class Decoded(
        val frame: Any?,
        val presentationUs: Long,
        val token: Long,
        val error: String?,
    )

    private class Cue(
        val startUs: Long,
        var endUs: Long,
        val cue: SubtitleCue,
    )

    private class SeekState(
        val targetUs: Long,
        val report: Boolean,
    ) {
        /** Still feeding the samples that decide which frame is shown. */
        var collecting = true

        /** Greatest presentation time fed so far not after the target. */
        var bestUs = NO_FRAME

        /** Samples fed after the target (decode order may still bring an earlier frame). */
        var beyond = 0
    }

    private class SeekRequest(
        val generation: Long,
        val timeUs: Long,
    )

    private sealed class ReaderItem {
        class Prepared(
            val tracks: List<DemuxedTrack>,
            val durationUs: Long,
            val seekMap: SeekMap?,
            val chapters: List<dev.nucleusframework.mediaplayer.demux.ContainerChapter>,
        ) : ReaderItem()

        class Sample(
            val generation: Long,
            val sample: DemuxedSample,
        ) : ReaderItem()

        class End(
            val generation: Long,
        ) : ReaderItem()

        class Failed(
            val kind: SessionErrorKind,
            val message: String,
        ) : ReaderItem()
    }

    private companion object {
        val START =
            kotlin.time.TimeSource.Monotonic
                .markNow()
        const val US_PER_MS = 1000L
        const val TICK_MS = 4L
        const val STATS_EVERY_TICKS = 25L
        const val READER_CHANNEL = 32
        const val VIDEO_QUEUE = 90
        const val AUDIO_QUEUE_US = 2_000_000L
        const val HARD_QUEUE = 2_000
        const val MAX_FRAMES = 6
        const val MAX_DECODER_DEPTH = 32
        const val REORDER_MARGIN = 4
        const val AUDIO_AHEAD_US = 600_000L
        const val AUDIO_PRIME_US = 150_000L
        const val AUDIO_PACKET_GUESS_US = 20_000L
        const val FRAME_RATE_SAMPLES = 16
        const val SNAP_TOLERANCE_US = 1_000L
        const val SEEK_TIMEOUT_MS = 3_000L
        const val DEFAULT_CUE_US = 3_000_000L
        const val NO_FRAME = Long.MIN_VALUE
    }
}

/** The short name of a codec ([VideoPlayerError.CodecError.codec]) for a sample MIME type. */
internal fun codecName(mime: String?): String? =
    when (mime) {
        null -> null
        MimeTypes.VIDEO_H264 -> "H.264"
        MimeTypes.VIDEO_H265 -> "HEVC"
        MimeTypes.VIDEO_VP8 -> "VP8"
        MimeTypes.VIDEO_VP9 -> "VP9"
        MimeTypes.VIDEO_AV1 -> "AV1"
        MimeTypes.VIDEO_MP4V -> "MPEG-4 Part 2"
        MimeTypes.VIDEO_MPEG2 -> "MPEG-2"
        MimeTypes.VIDEO_VC1, MimeTypes.VIDEO_WMV3 -> "VC-1"
        MimeTypes.AUDIO_AAC -> "AAC"
        MimeTypes.AUDIO_MPEG -> "MP3"
        MimeTypes.AUDIO_FLAC -> "FLAC"
        MimeTypes.AUDIO_VORBIS -> "Vorbis"
        MimeTypes.AUDIO_OPUS -> "Opus"
        MimeTypes.AUDIO_AC3 -> "AC-3"
        MimeTypes.AUDIO_E_AC3 -> "E-AC-3"
        MimeTypes.AUDIO_DTS -> "DTS"
        MimeTypes.AUDIO_TRUEHD -> "TrueHD"
        else -> mime.substringAfter('/')
    }
