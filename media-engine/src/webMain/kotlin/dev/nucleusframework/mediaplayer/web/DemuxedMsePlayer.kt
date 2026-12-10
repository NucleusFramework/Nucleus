package dev.nucleusframework.mediaplayer.web

import dev.nucleusframework.mediaplayer.MediaChapter
import dev.nucleusframework.mediaplayer.MediaDataSources
import dev.nucleusframework.mediaplayer.MediaTrack
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.VideoPlayerError
import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.DemuxedSample
import dev.nucleusframework.mediaplayer.demux.DemuxedTrack
import dev.nucleusframework.mediaplayer.demux.Demuxer
import dev.nucleusframework.mediaplayer.engine.demuxed.ClosedCaptions
import dev.nucleusframework.mediaplayer.engine.demuxed.DemuxedContainers
import dev.nucleusframework.mediaplayer.engine.demuxed.Fmp4Writer
import dev.nucleusframework.mediaplayer.engine.demuxed.MseRemuxer
import dev.nucleusframework.mediaplayer.engine.demuxed.codecName
import dev.nucleusframework.mediaplayer.subtitle.SubtitleCue
import dev.nucleusframework.mediaplayer.util.TaggedLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.w3c.dom.HTMLVideoElement
import org.w3c.dom.events.Event
import kotlin.coroutines.resume
import kotlin.js.JsAny

private val logger = TaggedLogger("DemuxedMse")

/**
 * The containers browsers do not play, or play without their subtitle tracks and off the frame
 * grid (Matroska's millisecond times): Matroska, WebM and FLV always, Ogg where the element
 * refuses it (Safari). Demuxed in Kotlin (the ported
 * Media3 extractors), remuxed to fragmented MP4 by [MseRemuxer] and played through MSE, as
 * flv.js does; subtitle tracks and CEA-608 / 708 captions are decoded here and sent as cues.
 * Built in: [WebStreaming.playerFor] falls back to it when no module handles the URI.
 */
internal object DemuxedMsePlayer : WebStreamingPlayer {
    override fun handles(uri: String): Boolean {
        if (!DemuxedContainers.hasExtension(uri)) return false
        return when (
            uri
                .substringBefore('#')
                .substringBefore('?')
                .substringAfterLast('.')
                .lowercase()
        ) {
            "ogg", "oga", "ogv", "opus" -> !canPlayNatively("audio/ogg")
            else -> true
        }
    }

    override fun attach(
        video: HTMLVideoElement,
        uri: String,
        headers: Map<String, String>,
        events: WebStreamEvents,
    ): WebStream =
        DemuxedMseStream(video, WebRangeSource(uri, headers, MediaDataSources.lookup(uri)), events).also { it.start() }
}

private class DemuxedMseStream(
    private val video: HTMLVideoElement,
    private val source: WebRangeSource,
    private val events: WebStreamEvents,
) : WebStream {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var released = false
    private lateinit var demuxer: Demuxer
    private lateinit var remuxer: MseRemuxer
    private var mse: JsAny? = null
    private val keys = mutableListOf<String>()

    /** The pump, or a seek then the pump: one at a time. */
    private var work: Job? = null
    private var ended = false

    private var textTrack: DemuxedTrack? = null

    /** The audio tracks MSE refused (their codec), by track id. */
    private val refusedAudio = HashSet<Int>()

    override val bytesReceived: Long get() = source.meter.bytesReceived

    override val downloadBitsPerSecond: Long get() = source.meter.bitsPerSecond
    private var captionChannel: ClosedCaptions.Channel? = null
    private var shownCues: List<SubtitleCue> = emptyList()
    private var reportedChannels: Set<ClosedCaptions.Channel> = emptySet()
    private val onSeeking: (Event) -> Unit = { seekIfNeeded() }

    fun start() {
        scope.launch {
            try {
                open()
            } catch (e: CancellationException) {
                throw e
            } catch (e: FetchException) {
                fail(
                    if (e.status > 0) {
                        VideoPlayerError.SourceError(e.message.orEmpty())
                    } else {
                        VideoPlayerError.NetworkError(e.message.orEmpty())
                    },
                )
            } catch (
                // A parser may throw anything on a broken file.
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                logger.w { "cannot remux, playing natively: $e" }
                unsupported()
            }
        }
    }

    private suspend fun open() {
        if (!mseAvailable()) return unsupported()
        source.ensure(0)
        demuxer = prepareDemuxer() ?: return unsupported()
        remuxer = MseRemuxer(demuxer.tracks.values)
        chooseAudio()
        remuxer.unsupported?.let {
            logger.i { "${demuxer.containerName}: $it, playing natively" }
            val videoFormat = remuxer.videoTrack?.format
            return if (videoFormat != null && !Fmp4Writer.writes(videoFormat)) unsupportedVideo() else unsupported()
        }
        // The video writer needs the first key frame (VP9 keeps its profile there).
        val held = ArrayList<MseRemuxer.Segment>()
        while (!remuxer.ready) held += remuxer.offer(readSample() ?: break)
        if (!remuxer.ready) return unsupported()
        val mimes =
            listOfNotNull(
                remuxer.videoWriter?.let { VIDEO to it.mimeType },
                remuxer.audioWriter?.let { AUDIO to it.mimeType },
            )
        mimes.firstOrNull { !mseSupports(it.second) }?.let {
            logger.i { "MSE refuses ${it.second}, playing natively" }
            return if (it.first == VIDEO) unsupportedVideo() else unsupported()
        }
        val handle =
            suspendCancellableCoroutine { cont ->
                var created: JsAny? = null
                // Kept at once, so release() detaches it whatever happens next.
                created = mseCreate(video) { created?.let { if (cont.isActive) cont.resume(it) } }
                mse = created
            }
        for ((key, mime) in mimes) {
            if (!mseAddBuffer(handle, key, mime)) return unsupported()
            keys += key
        }
        demuxer.seekMap?.durationUs?.takeIf { it > 0 && it != C.TIME_UNSET }?.let {
            mseSetDuration(handle, it / US_PER_S)
        }
        append(remuxer.inits() + held)
        reportTracks()
        reportChapters()
        video.addEventListener("seeking", onSeeking)
        scope.launch { tickCues() }
        work = scope.launch { pump() }
    }

    private fun reportChapters() {
        val chapters = demuxer.chapters.takeIf { it.isNotEmpty() } ?: return
        val durationUs = demuxer.seekMap?.durationUs?.takeIf { it > 0 && it != C.TIME_UNSET } ?: 0L
        events.onChapters(
            chapters.map { c ->
                val end = c.endUs.takeIf { it != C.TIME_UNSET } ?: durationUs
                MediaChapter(c.title, c.startUs / US_PER_MS, maxOf(c.startUs, end) / US_PER_MS)
            },
        )
    }

    private suspend fun prepareDemuxer(): Demuxer? {
        repeat(MAX_RETRIES) {
            try {
                val d = Demuxer.create(source) ?: return null
                d.prepare()
                return d
            } catch (e: NeedDataException) {
                // Matroska reads its Cues at the end of the file: fetch them, then start over.
                source.ensure(e.position)
            }
        }
        return null
    }

    /**
     * The default audio track if MSE takes its codec, else the first other one it takes; with
     * none, the video plays alone. The refused ones are listed unsupported, so the app can tell
     * why the sound is missing.
     */
    private fun chooseAudio() {
        val candidates =
            remuxer.audioTracks.sortedByDescending { it == remuxer.audioTrack }
        for (track in candidates) {
            val writer = remuxer.selectAudio(track)
            if (writer != null && mseSupports(writer.mimeType)) return
            refusedAudio += track.id
        }
        if (remuxer.audioTracks.isNotEmpty() && remuxer.videoTrack != null) {
            logger.i { "no audio track MSE takes: playing the video alone" }
            remuxer.dropAudio()
        } else {
            // Audio only and none playable: the element may still play it.
            remuxer.audioTracks.firstOrNull()?.let { remuxer.selectAudio(it) }
        }
    }

    /** The next sample, the bytes it needs fetched first; null at the end of the media. */
    private suspend fun readSample(): DemuxedSample? {
        var attempts = 0
        while (true) {
            source.ensure(source.readEnd)
            try {
                return demuxer.readSample()
            } catch (e: NeedDataException) {
                // A read past the window (a huge sample, a jump): the extractor's state is lost
                // midway, so read again from a seek point, skipping what went out.
                if (++attempts > MAX_RETRIES) throw e
                source.ensure(e.position)
                val target = remuxer.restart()
                source.ensure(demuxer.seekPosition(target))
                demuxer.seekTo(target)
            }
        }
    }

    private suspend fun pump() {
        val handle = mse ?: return
        while (scope.isActive && !released) {
            val now = currentTimeOf(video)
            val ahead =
                keys.minOfOrNull { mseBufferedEnd(handle, it, now).let { end -> if (end < 0) 0.0 else end - now } }
                    ?: 0.0
            if (ended || ahead > AHEAD_S) {
                evictBehind(handle, now, BEHIND_S)
                delay(IDLE_MS)
                continue
            }
            val sample = readSample()
            if (sample == null) {
                append(remuxer.flush())
                mseEndOfStream(handle)
                ended = true
            } else {
                append(remuxer.offer(sample))
            }
        }
    }

    private suspend fun append(segments: List<MseRemuxer.Segment>) {
        val handle = mse ?: return
        for (segment in segments) {
            val key = if (segment.target == MseRemuxer.Target.VIDEO) VIDEO else AUDIO
            if (key !in keys) continue
            val bytes = latin1(segment.data)
            var result = appendOnce(handle, key, bytes)
            if (result == "quota") {
                // Full: drop all but the last seconds behind the playhead and try again.
                evictBehind(handle, currentTimeOf(video), KEEP_BEHIND_S)
                result = appendOnce(handle, key, bytes)
            }
            if (result.isNotEmpty() && result != "closed") {
                fail(VideoPlayerError.CodecError("MSE refused the remuxed $key ($result)"))
                return
            }
        }
    }

    private suspend fun appendOnce(
        handle: JsAny,
        key: String,
        bytes: String,
    ): String =
        suspendCancellableCoroutine { cont ->
            mseAppend(handle, key, bytes) { if (cont.isActive) cont.resume(it) }
        }

    private suspend fun evictBehind(
        handle: JsAny,
        now: Double,
        keep: Double,
    ) {
        for (key in keys) {
            val start = mseBufferedStart(handle, key)
            if (start >= 0 && now - start > keep + EVICT_SLACK_S) {
                suspendCancellableCoroutine { cont ->
                    mseRemove(handle, key, 0.0, now - keep) { if (cont.isActive) cont.resume(Unit) }
                }
            }
        }
    }

    /** A seek outside what is buffered: clear the buffers and demux again from there. */
    private fun seekIfNeeded() {
        val handle = mse ?: return
        if (released) return
        val now = currentTimeOf(video)
        if (keys.all { mseBufferedEnd(handle, it, now) >= 0 }) return
        resync(now)
    }

    private fun resync(timeS: Double) {
        val handle = mse ?: return
        val previous = work
        work =
            scope.launch {
                previous?.cancelAndJoin()
                keys.forEach { mseAbort(handle, it) }
                for (key in keys) {
                    suspendCancellableCoroutine { cont ->
                        mseRemove(handle, key, 0.0, Double.POSITIVE_INFINITY) { if (cont.isActive) cont.resume(Unit) }
                    }
                }
                val timeUs = (timeS * US_PER_S).toLong()
                remuxer.reset(timeUs)
                source.ensure(demuxer.seekPosition(timeUs))
                demuxer.seekTo(timeUs)
                ended = false
                append(remuxer.inits())
                pump()
            }
    }

    private suspend fun tickCues() {
        while (scope.isActive && !released) {
            val nowUs = (currentTimeOf(video) * US_PER_S).toLong()
            remuxer.captions.advance(nowUs)
            if (remuxer.captions.channels != reportedChannels) reportTracks()
            val channel = captionChannel
            val active =
                when {
                    channel != null -> remuxer.captions.cues(channel)
                    else -> textTrack?.let { remuxer.cuesAt(it.id, nowUs) }.orEmpty()
                }
            if (active != shownCues) {
                shownCues = active
                events.onStyledCues(active)
            }
            delay(CUE_TICK_MS)
        }
    }

    override fun selectTrack(id: String) {
        if (released || !::remuxer.isInitialized) return
        ClosedCaptions.Channel.entries.firstOrNull { captionTrackId(it) == id }?.let {
            captionChannel = it
            textTrack = null
            reportTracks()
            return
        }
        remuxer.textTracks.firstOrNull { trackId(it) == id }?.let {
            textTrack = it
            captionChannel = null
            reportTracks()
            return
        }
        remuxer.audioTracks.firstOrNull { trackId(it) == id }?.let { switchAudio(it) }
    }

    override fun clearTrackSelection(type: TrackType) {
        if (released || !::remuxer.isInitialized) return
        when (type) {
            TrackType.TEXT -> {
                textTrack = null
                captionChannel = null
                reportTracks()
            }
            TrackType.AUDIO -> remuxer.audioTracks.firstOrNull()?.let { switchAudio(it) }
            TrackType.VIDEO -> Unit
        }
    }

    private fun switchAudio(track: DemuxedTrack) {
        val handle = mse ?: return
        if (track == remuxer.audioTrack || AUDIO !in keys || track.id in refusedAudio) return
        val writer = remuxer.selectAudio(track) ?: return
        if (!mseChangeType(handle, AUDIO, writer.mimeType)) {
            logger.w { "cannot switch the audio to ${writer.mimeType}" }
            return
        }
        reportTracks()
        resync(currentTimeOf(video))
    }

    private fun reportTracks() {
        reportedChannels = remuxer.captions.channels.toSet()
        val tracks =
            listOfNotNull(remuxer.videoTrack) + remuxer.audioTracks + remuxer.textTracks
        events.onTracks(
            tracks.mapNotNull { t ->
                val f = t.format ?: return@mapNotNull null
                MediaTrack(
                    id = trackId(t),
                    type =
                        when (t.type) {
                            C.TRACK_TYPE_VIDEO -> TrackType.VIDEO
                            C.TRACK_TYPE_AUDIO -> TrackType.AUDIO
                            else -> TrackType.TEXT
                        },
                    label = f.label,
                    language = f.language,
                    width = f.width.coerceAtLeast(0),
                    height = f.height.coerceAtLeast(0),
                    bitrate = f.averageBitrate.coerceAtLeast(0),
                    selected = t == remuxer.videoTrack || t == remuxer.audioTrack || t == textTrack,
                    codec = codecName(f.sampleMimeType),
                    isSupported = t.id !in refusedAudio,
                )
            } +
                reportedChannels.map { channel ->
                    MediaTrack(
                        id = captionTrackId(channel),
                        type = TrackType.TEXT,
                        label = if (channel == ClosedCaptions.Channel.CEA608) "CC1" else "CEA-708",
                        selected = channel == captionChannel,
                    )
                },
        )
    }

    private fun unsupported() {
        if (released) return
        release()
        events.onUnsupported()
    }

    // The element is tried anyway; the engine fails naming the codec if it shows no picture.
    private fun unsupportedVideo() {
        val codec = codecName(remuxer.videoTrack?.format?.sampleMimeType) ?: return unsupported()
        if (released) return
        release()
        events.onVideoCodecUnsupported(codec)
    }

    private fun fail(error: VideoPlayerError) {
        if (released) return
        release()
        events.onError(error)
    }

    override fun release() {
        if (released) return
        released = true
        scope.cancel()
        video.removeEventListener("seeking", onSeeking)
        mse?.let(::mseRelease)
        mse = null
        source.close()
    }

    private companion object {
        const val VIDEO = "video"
        const val AUDIO = "audio"
        const val US_PER_S = 1_000_000.0
        const val US_PER_MS = 1_000L
        const val AHEAD_S = 30.0
        const val BEHIND_S = 30.0
        const val KEEP_BEHIND_S = 3.0
        const val EVICT_SLACK_S = 10.0
        const val IDLE_MS = 250L
        const val CUE_TICK_MS = 40L
        const val MAX_RETRIES = 32
        const val BYTE_MASK = 0xFF

        fun trackId(track: DemuxedTrack): String =
            when (track.type) {
                C.TRACK_TYPE_VIDEO -> "v:${track.id}"
                C.TRACK_TYPE_AUDIO -> "a:${track.id}"
                else -> "t:${track.id}"
            }

        fun captionTrackId(channel: ClosedCaptions.Channel): String =
            if (channel == ClosedCaptions.Channel.CEA608) "t:cc1" else "t:cea708-1"

        fun latin1(data: ByteArray): String =
            CharArray(data.size) { (data[it].toInt() and BYTE_MASK).toChar() }.concatToString()
    }
}
