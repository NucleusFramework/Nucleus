package dev.nucleusframework.mediaplayer.engine.demuxed

import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.DemuxedSample
import dev.nucleusframework.mediaplayer.demux.DemuxedTrack
import dev.nucleusframework.mediaplayer.demux.MimeTypes
import dev.nucleusframework.mediaplayer.subtitle.SubtitleCue
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Turns the samples of a demuxed container into fragmented MP4 for MSE, one stream for the video
 * track and one for the audio track, and keeps the cues of its subtitle tracks and closed
 * captions. The web plays Matroska and FLV this way; this class holds the logic, the web only
 * moves bytes.
 *
 * Video goes out a GOP at a time (decode times are the GOP's sorted presentation times, the
 * container having none), audio about every [AUDIO_BATCH_US].
 */
internal class MseRemuxer(
    tracks: Collection<DemuxedTrack>,
) {
    /** Which SourceBuffer a [Segment] goes to. */
    enum class Target { VIDEO, AUDIO }

    /** Bytes for one SourceBuffer: an init segment or a fragment. */
    class Segment(
        val target: Target,
        val data: ByteArray,
    )

    private class Cue(
        val startUs: Long,
        var endUs: Long,
        val cue: SubtitleCue,
    )

    val videoTrack: DemuxedTrack? = tracks.firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.format != null }
    val audioTracks: List<DemuxedTrack> = tracks.filter { it.type == C.TRACK_TYPE_AUDIO && it.format != null }
    val textTracks: List<DemuxedTrack> =
        tracks.filter { it.type == C.TRACK_TYPE_TEXT && it.format?.let { f -> DemuxedText(f).supported } == true }

    /** The audio track played; switched by [selectAudio]. */
    var audioTrack: DemuxedTrack? = audioTracks.firstOrNull()
        private set

    var videoWriter: Fmp4Writer? = null
        private set
    var audioWriter: Fmp4Writer? = audioTrack?.format?.let { Fmp4Writer.audio(it) }
        private set

    /** Why the media cannot be remuxed, or null. */
    val unsupported: String?
        get() =
            when {
                videoTrack == null && audioTrack == null -> "no audio or video track"
                videoTrack != null && !Fmp4Writer.writes(videoTrack.format!!) ->
                    "video codec ${videoTrack.format?.sampleMimeType}"
                audioTrack != null && audioWriter == null -> "audio codec ${audioTrack?.format?.sampleMimeType}"
                else -> null
            }

    /** Whether both writers exist (the video one needs the first key frame): the inits can go out. */
    val ready: Boolean get() =
        (videoTrack == null || videoWriter != null) &&
            (audioTrack == null || audioWriter != null)

    val captions = ClosedCaptions()
    private val hevc = videoTrack?.format?.sampleMimeType == MimeTypes.VIDEO_H265
    private val text = textTracks.associate { it.id to DemuxedText(it.format!!) }
    private val cues = HashMap<Int, List<Cue>>()

    private val pendingVideo = ArrayList<DemuxedSample>()
    private val pendingAudio = ArrayList<DemuxedSample>()
    private var frameDurationUs = DEFAULT_FRAME_US

    // The container's frame rate, else the common rate the first GOP's spacing is (0: none).
    private var frameRate: Double =
        videoTrack
            ?.format
            ?.frameRate
            ?.takeIf { it > 0f }
            ?.toDouble() ?: 0.0
    private var lastAudioUs = C.TIME_UNSET
    private var lastAudioDurationUs = 0L
    private val aacFrameUs: Long?
        get() =
            audioTrack?.format?.takeIf { it.sampleMimeType == MimeTypes.AUDIO_AAC && it.sampleRate > 0 }?.let {
                AAC_FRAME * US_PER_S / it.sampleRate
            }

    // What went out already, so a read restarted from a seek point skips it (see [restart]).
    private var emittedGopUs = C.TIME_UNSET
    private var emittedAudioUs = C.TIME_UNSET
    private var skipVideoUntilAfter = C.TIME_UNSET
    private var skipAudioUntilAfter = C.TIME_UNSET
    private var waitingForKey = true
    private var startUs = 0L

    /** The init segment of each stream, once [ready]. */
    fun inits(): List<Segment> =
        listOfNotNull(
            videoWriter?.let { Segment(Target.VIDEO, it.init()) },
            audioWriter?.let { Segment(Target.AUDIO, it.init()) },
        )

    /**
     * Takes the next sample in file order and returns the segments it completes. Before [ready],
     * samples are held, not lost.
     */
    fun offer(sample: DemuxedSample): List<Segment> {
        val video = videoTrack
        return when (sample.trackId) {
            video?.id -> offerVideo(sample)
            audioTrack?.id -> offerAudio(sample)
            else -> {
                addCue(sample)
                emptyList()
            }
        }
    }

    private fun offerVideo(sample: DemuxedSample): List<Segment> {
        if (skipVideoUntilAfter != C.TIME_UNSET) {
            if (!sample.isKeyFrame || sample.timeUs <= skipVideoUntilAfter) return emptyList()
            skipVideoUntilAfter = C.TIME_UNSET
        }
        if (waitingForKey) {
            if (!sample.isKeyFrame) return emptyList()
            waitingForKey = false
        }
        if (videoWriter == null) {
            videoWriter = Fmp4Writer.video(videoTrack!!.format!!, sample.data) ?: return emptyList()
        }
        val out = ArrayList<Segment>(1)
        if (sample.isKeyFrame && pendingVideo.isNotEmpty() || pendingVideo.size >= MAX_GOP) {
            out += flushVideo(nextKeyUs = sample.timeUs)
        }
        pendingVideo += sample
        return out
    }

    private fun offerAudio(sample: DemuxedSample): List<Segment> {
        if (skipAudioUntilAfter != C.TIME_UNSET) {
            if (sample.timeUs <= skipAudioUntilAfter) return emptyList()
            skipAudioUntilAfter = C.TIME_UNSET
        }
        pendingAudio += sample
        val span = sample.timeUs - pendingAudio.first().timeUs
        return if (ready && span >= AUDIO_BATCH_US) listOf(flushAudio()) else emptyList()
    }

    /** Everything held, at the end of the media. */
    fun flush(): List<Segment> {
        if (!ready) return emptyList()
        return listOfNotNull(
            if (pendingVideo.isNotEmpty()) flushVideo(nextKeyUs = C.TIME_UNSET) else null,
            if (pendingAudio.isNotEmpty()) flushAudio() else null,
        )
    }

    private fun flushVideo(nextKeyUs: Long): Segment {
        val batch = pendingVideo.toList()
        pendingVideo.clear()
        if (frameRate <= 0.0 && batch.size > 1) {
            val times = batch.map { it.timeUs }.sorted()
            frameRate = commonRate(US_PER_S.toDouble() * (batch.size - 1) / (times.last() - times.first()))
        }
        val presentation = batch.map { snap(it.timeUs) }
        val decode = presentation.sorted()
        if (batch.size > 1) frameDurationUs = maxOf(1, (decode.last() - decode.first()) / (batch.size - 1))
        val samples =
            batch.mapIndexed { i, s ->
                val next =
                    when {
                        i + 1 < batch.size -> decode[i + 1]
                        nextKeyUs != C.TIME_UNSET -> snap(nextKeyUs)
                        else -> C.TIME_UNSET
                    }
                val duration = if (next != C.TIME_UNSET && next > decode[i]) next - decode[i] else frameDurationUs
                Fmp4Writer.Sample(
                    if (hevc || videoTrack?.format?.sampleMimeType == MimeTypes.VIDEO_H264) {
                        DemuxedTracks.toLengthPrefixed(s.data)
                    } else {
                        s.data
                    },
                    decodeUs = decode[i],
                    presentationUs = presentation[i],
                    durationUs = duration,
                    keyFrame = s.isKeyFrame,
                )
            }
        // Captions go to their decoders as the video goes out: a restarted read discards what was
        // held, and feeds it again.
        if (videoTrack?.format?.sampleMimeType == MimeTypes.VIDEO_H264 || hevc) {
            batch.forEach { captions.onVideoSample(it.data, it.timeUs, hevc) }
        }
        emittedGopUs = batch.first().timeUs
        return Segment(Target.VIDEO, videoWriter!!.fragment(samples))
    }

    private fun flushAudio(): Segment {
        val batch = pendingAudio.toList()
        pendingAudio.clear()
        val aacUs = aacFrameUs
        val times =
            batch.map { s ->
                // Containers round times to the millisecond: AAC frames are laid end to end instead.
                val predicted = if (lastAudioUs != C.TIME_UNSET) lastAudioUs + (aacUs ?: 0) else C.TIME_UNSET
                val t =
                    if (aacUs != null && predicted != C.TIME_UNSET && abs(s.timeUs - predicted) <= AAC_SNAP_US) {
                        predicted
                    } else {
                        s.timeUs
                    }
                lastAudioUs = t
                t
            }
        val frameUs = aacFrameUs
        val samples =
            batch.mapIndexed { i, s ->
                val duration =
                    frameUs ?: if (i + 1 < batch.size) times[i + 1] - times[i] else lastAudioDurationUs
                lastAudioDurationUs = duration
                Fmp4Writer.Sample(s.data, times[i], times[i], duration.coerceAtLeast(0), keyFrame = true)
            }
        emittedAudioUs = batch.last().timeUs
        return Segment(Target.AUDIO, audioWriter!!.fragment(samples))
    }

    /**
     * Matroska and FLV store milliseconds: a time within 1 ms of the frame grid is put on it, so
     * a seek to the end of a frame does not show the next one (whose rounded start is before it).
     */
    private fun snap(timeUs: Long): Long {
        val rate = frameRate
        if (rate <= 0.0) return timeUs
        val n = (timeUs * rate / US_PER_S).roundToLong()
        val exact = (n * US_PER_S / rate).roundToLong()
        return if (abs(exact - timeUs) <= SNAP_TOLERANCE_US) exact else timeUs
    }

    private fun addCue(sample: DemuxedSample) {
        val decoder = text[sample.trackId] ?: return
        var list = cues[sample.trackId].orEmpty()
        if (decoder.samplesEndPrevious) {
            list.filter { it.startUs < sample.timeUs && it.endUs > sample.timeUs }.forEach { it.endUs = sample.timeUs }
        }
        val (end, cue) = decoder.decode(sample.data, sample.timeUs) ?: return
        if (list.none { it.startUs == sample.timeUs && it.cue == cue }) list = list + Cue(sample.timeUs, end, cue)
        cues[sample.trackId] = list
    }

    /** The cues of text track [trackId] showing at [nowUs]. */
    fun cuesAt(
        trackId: Int,
        nowUs: Long,
    ): List<SubtitleCue> = cues[trackId].orEmpty().filter { nowUs >= it.startUs && nowUs < it.endUs }.map { it.cue }

    /**
     * Forgets what is held and makes the next samples skip what already went out; returns the
     * time to seek the demuxer to. For a read that failed midway (the bytes were not there yet).
     */
    fun restart(): Long {
        pendingVideo.clear()
        pendingAudio.clear()
        skipVideoUntilAfter = emittedGopUs
        skipAudioUntilAfter = emittedAudioUs
        waitingForKey = true
        val emitted = listOf(emittedGopUs, emittedAudioUs).filter { it != C.TIME_UNSET }
        return emitted.minOrNull() ?: startUs
    }

    /** After a seek to [timeUs] whose buffers were cleared: starts over from the next key frame. */
    fun reset(timeUs: Long) {
        pendingVideo.clear()
        pendingAudio.clear()
        emittedGopUs = C.TIME_UNSET
        emittedAudioUs = C.TIME_UNSET
        skipVideoUntilAfter = C.TIME_UNSET
        skipAudioUntilAfter = C.TIME_UNSET
        lastAudioUs = C.TIME_UNSET
        waitingForKey = true
        startUs = timeUs
        captions.flush()
    }

    /** Plays [track] from now on; its writer, or null when its codec cannot be written. */
    fun selectAudio(track: DemuxedTrack): Fmp4Writer? {
        val writer = track.format?.let { Fmp4Writer.audio(it) } ?: return null
        audioTrack = track
        audioWriter = writer
        return writer
    }

    /** Plays no audio from now on (no track MSE takes): its samples are dropped. */
    fun dropAudio() {
        audioTrack = null
        audioWriter = null
    }

    internal companion object {
        private const val AUDIO_BATCH_US = 500_000L
        private const val DEFAULT_FRAME_US = 40_000L
        private const val MAX_GOP = 600
        private const val AAC_FRAME = 1024L
        private const val AAC_SNAP_US = 1_500L
        private const val US_PER_S = 1_000_000L
        private const val SNAP_TOLERANCE_US = 1_000L
        private val COMMON_RATES =
            doubleArrayOf(
                24_000 / 1_001.0,
                24.0,
                25.0,
                30_000 / 1_001.0,
                30.0,
                48.0,
                50.0,
                60_000 / 1_001.0,
                60.0,
                120.0,
            )
        private const val RATE_TOLERANCE = 0.005

        /** The common frame rate nearest [estimate], if within half a percent; else 0. */
        fun commonRate(estimate: Double): Double =
            COMMON_RATES.minBy { abs(it - estimate) }.takeIf { abs(it - estimate) <= it * RATE_TOLERANCE } ?: 0.0
    }
}
