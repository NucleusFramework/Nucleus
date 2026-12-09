package dev.nucleusframework.mediaplayer.demux

import dev.nucleusframework.mediaplayer.demux.mkv.MatroskaExtractor
import dev.nucleusframework.mediaplayer.demux.mkv.MatroskaText
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The Matroska / WebM port against the shared fixtures. Expected values come from
 * `ffprobe -show_entries packet=stream_index,pts,flags,size` and `-show_entries stream=…`.
 */
class MatroskaExtractorTest {
    /** Per-track totals of a full read. */
    private class TrackStats(
        val count: Int,
        val bytes: Long,
        val keyFrames: Int,
        val firstUs: Long,
        val lastUs: Long,
    )

    private fun stats(
        samples: List<DemuxedSample>,
        trackId: Int,
    ): TrackStats {
        val own = samples.filter { it.trackId == trackId }
        return TrackStats(
            count = own.size,
            bytes = own.sumOf { it.data.size.toLong() },
            keyFrames = own.count { it.isKeyFrame },
            firstUs = own.first().timeUs,
            lastUs = own.last().timeUs,
        )
    }

    private fun Demuxer.trackOf(type: Int): DemuxedTrack = tracks.values.single { it.type == type }

    private fun assertTrack(
        expected: TrackStats,
        actual: TrackStats,
    ) {
        assertEquals(expected.count, actual.count, "sample count")
        assertEquals(expected.bytes, actual.bytes, "sample bytes")
        assertEquals(expected.keyFrames, actual.keyFrames, "key frames")
        assertEquals(expected.firstUs, actual.firstUs, "first timestamp")
        assertEquals(expected.lastUs, actual.lastUs, "last timestamp")
    }

    private fun assertAnnexB(
        samples: List<DemuxedSample>,
        trackId: Int,
    ) {
        for (sample in samples.filter { it.trackId == trackId }) {
            assertContentEquals(
                byteArrayOf(0, 0, 0, 1),
                sample.data.copyOf(4),
                "H.264 sample at ${sample.timeUs} lacks a start code",
            )
        }
    }

    private fun assertFrameRate(
        expected: Float,
        format: Format,
    ) {
        assertTrue(abs(format.frameRate - expected) < 0.01f, "frame rate ${format.frameRate}")
    }

    @Test
    fun colorsMkvH264AndAac() {
        val (demuxer, samples) = DemuxFixtures.samples("colors-6s.mkv")
        assertEquals("Matroska", demuxer.containerName)
        assertEquals(2, demuxer.tracks.size)
        val video = demuxer.trackOf(C.TRACK_TYPE_VIDEO)
        val audio = demuxer.trackOf(C.TRACK_TYPE_AUDIO)
        val videoFormat = assertNotNull(video.format)
        assertEquals(MimeTypes.VIDEO_H264, videoFormat.sampleMimeType)
        assertEquals(MimeTypes.VIDEO_MATROSKA, videoFormat.containerMimeType)
        assertEquals(320, videoFormat.width)
        assertEquals(240, videoFormat.height)
        assertFrameRate(30f, videoFormat)
        assertTrue(videoFormat.codecs!!.startsWith("avc1."))
        assertEquals(2, videoFormat.initializationData.size, "SPS + PPS")
        videoFormat.initializationData.forEach { assertContentEquals(byteArrayOf(0, 0, 0, 1), it.copyOf(4)) }
        val audioFormat = assertNotNull(audio.format)
        assertEquals(MimeTypes.AUDIO_AAC, audioFormat.sampleMimeType)
        assertEquals(48_000, audioFormat.sampleRate)
        assertEquals(2, audioFormat.channelCount)
        assertEquals("mp4a.40.2", audioFormat.codecs)

        val seekMap = assertNotNull(demuxer.seekMap)
        assertTrue(seekMap.isSeekable)
        assertEquals(6_016_000, seekMap.durationUs)

        assertTrack(TrackStats(180, 33_183, 2, 0, 5_967_000), stats(samples, video.id))
        assertTrack(TrackStats(282, 96_584, 282, 0, 5_995_000), stats(samples, audio.id))
        assertAnnexB(samples, video.id)
        assertTrue(samples.first { it.trackId == video.id }.isKeyFrame)
    }

    @Test
    fun longMkv() {
        val (demuxer, samples) = DemuxFixtures.samples("long-60s.mkv")
        val video = demuxer.trackOf(C.TRACK_TYPE_VIDEO)
        val audio = demuxer.trackOf(C.TRACK_TYPE_AUDIO)
        assertEquals(60_010_000, assertNotNull(demuxer.seekMap).durationUs)
        assertTrack(TrackStats(1_800, 329_527, 20, 0, 59_967_000), stats(samples, video.id))
        assertTrack(TrackStats(2_813, 960_493, 2_813, 0, 59_989_000), stats(samples, audio.id))
        assertAnnexB(samples, video.id)
    }

    @Test
    fun seekLandsOnACueAndAKeyFrame() {
        val demuxer = assertNotNull(Demuxer.create(DemuxFixtures.source("long-60s.mkv")))
        demuxer.prepare()
        val video = demuxer.trackOf(C.TRACK_TYPE_VIDEO)
        val seekMap = assertNotNull(demuxer.seekMap) as ChunkIndex
        assertTrue(seekMap.length > 1, "cues")
        for (targetUs in longArrayOf(0, 1_000_000, 12_345_000, 30_000_000, 45_500_000, 59_000_000)) {
            val cueUs = demuxer.seekTo(targetUs)
            assertTrue(cueUs <= targetUs, "cue $cueUs after $targetUs")
            assertTrue(cueUs in seekMap.timesUs, "$cueUs is not a cue time")
            val next = generateSequence { demuxer.readSample() }.first { it.trackId == video.id }
            assertTrue(next.isKeyFrame, "first video sample after seeking to $targetUs is not a key frame")
            assertEquals(cueUs, next.timeUs)
        }
        // Seeking back to the start replays the first sample.
        assertEquals(0, demuxer.seekTo(0))
        assertEquals(0, assertNotNull(demuxer.readSample()).timeUs)
    }

    @Test
    fun seekInColorsMkv() {
        val demuxer = assertNotNull(Demuxer.create(DemuxFixtures.source("colors-6s.mkv")))
        demuxer.prepare()
        val video = demuxer.trackOf(C.TRACK_TYPE_VIDEO)
        val cueUs = demuxer.seekTo(4_000_000)
        assertTrue(cueUs <= 4_000_000)
        val next = generateSequence { demuxer.readSample() }.first { it.trackId == video.id }
        assertTrue(next.isKeyFrame)
        assertEquals(cueUs, next.timeUs)
    }

    @Test
    fun videoOnlyMkv() {
        val (demuxer, samples) = DemuxFixtures.samples("video-only-3s.mkv")
        val video = demuxer.tracks.values.single()
        assertEquals(C.TRACK_TYPE_VIDEO, video.type)
        val format = assertNotNull(video.format)
        assertEquals(320, format.width)
        assertEquals(180, format.height)
        assertFrameRate(30f, format)
        assertEquals(3_000_000, assertNotNull(demuxer.seekMap).durationUs)
        assertTrack(TrackStats(90, 19_564, 1, 0, 2_967_000), stats(samples, video.id))
        assertAnnexB(samples, video.id)
    }

    @Test
    fun portraitMkv() {
        val (demuxer, samples) = DemuxFixtures.samples("portrait-2s.mkv")
        val video = demuxer.trackOf(C.TRACK_TYPE_VIDEO)
        val audio = demuxer.trackOf(C.TRACK_TYPE_AUDIO)
        val format = assertNotNull(video.format)
        assertEquals(240, format.width)
        assertEquals(320, format.height)
        assertEquals(0, format.rotationDegrees)
        assertEquals(2_005_000, assertNotNull(demuxer.seekMap).durationUs)
        assertTrack(TrackStats(60, 6_560, 1, 0, 1_967_000), stats(samples, video.id))
        assertTrack(TrackStats(94, 32_486, 94, 0, 1_984_000), stats(samples, audio.id))
    }

    @Test
    fun audioOnlyMka() {
        val (demuxer, samples) = DemuxFixtures.samples("audio-only-3s.mka")
        val audio = demuxer.tracks.values.single()
        assertEquals(C.TRACK_TYPE_AUDIO, audio.type)
        val format = assertNotNull(audio.format)
        assertEquals(MimeTypes.AUDIO_AAC, format.sampleMimeType)
        assertEquals(48_000, format.sampleRate)
        assertEquals(2, format.channelCount)
        assertEquals(3_008_000, assertNotNull(demuxer.seekMap).durationUs)
        assertTrack(TrackStats(141, 48_517, 141, 0, 2_987_000), stats(samples, audio.id))
    }

    @Test
    fun colorsWebmVp9AndOpus() {
        val (demuxer, samples) = DemuxFixtures.samples("colors-6s.webm")
        val video = demuxer.trackOf(C.TRACK_TYPE_VIDEO)
        val audio = demuxer.trackOf(C.TRACK_TYPE_AUDIO)
        val videoFormat = assertNotNull(video.format)
        assertEquals(MimeTypes.VIDEO_VP9, videoFormat.sampleMimeType)
        assertEquals(MimeTypes.VIDEO_WEBM, videoFormat.containerMimeType)
        assertEquals(320, videoFormat.width)
        assertEquals(240, videoFormat.height)
        val audioFormat = assertNotNull(audio.format)
        assertEquals(MimeTypes.AUDIO_OPUS, audioFormat.sampleMimeType)
        assertEquals(48_000, audioFormat.sampleRate)
        assertEquals(2, audioFormat.channelCount)
        // OpusHead, then the codec delay and the seek pre-roll as 8-byte little endian nanoseconds.
        assertEquals(3, audioFormat.initializationData.size)
        assertEquals("OpusHead", audioFormat.initializationData[0].copyOf(8).decodeToString())
        assertEquals(8, audioFormat.initializationData[1].size)
        assertEquals(8, audioFormat.initializationData[2].size)
        assertEquals(6_023_000, assertNotNull(demuxer.seekMap).durationUs)
        assertTrack(TrackStats(180, 25_452, 2, 0, 5_967_000), stats(samples, video.id))
        // ffprobe shows -7 … 6014 ms: FFmpeg subtracts the 7 ms CodecDelay, Media3 keeps the block times.
        assertTrack(TrackStats(302, 89_698, 302, 0, 6_021_000), stats(samples, audio.id))
    }

    @Test
    fun tracksMkvLanguagesLabelsAndFlags() {
        val (demuxer, samples) = DemuxFixtures.samples("tracks-6s.mkv")
        assertEquals(4, demuxer.tracks.size)
        val audio =
            demuxer.tracks.values
                .filter { it.type == C.TRACK_TYPE_AUDIO }
                .map { assertNotNull(it.format) }
        assertEquals(listOf("eng", "fre"), audio.map { it.language })
        assertEquals(listOf("English", "Français"), audio.map { it.label })
        assertEquals(listOf(C.SELECTION_FLAG_DEFAULT, 0), audio.map { it.selectionFlags })
        val text = demuxer.trackOf(C.TRACK_TYPE_TEXT)
        val textFormat = assertNotNull(text.format)
        assertEquals(MimeTypes.APPLICATION_SUBRIP, textFormat.sampleMimeType)
        assertEquals("eng", textFormat.language)
        assertEquals("English", textFormat.label)
        assertEquals(0, textFormat.selectionFlags)

        val audioIds =
            demuxer.tracks.values
                .filter { it.type == C.TRACK_TYPE_AUDIO }
                .map { it.id }
        audioIds.forEach { assertTrack(TrackStats(282, 96_584, 282, 0, 5_995_000), stats(samples, it)) }
        assertTrack(TrackStats(180, 33_183, 2, 0, 5_967_000), stats(samples, demuxer.trackOf(C.TRACK_TYPE_VIDEO).id))

        val cues = samples.filter { it.trackId == text.id }
        assertEquals(listOf(1_000_000L, 3_000_000L), cues.map { it.timeUs })
        val decoded = cues.map { assertNotNull(MatroskaText.decode(MimeTypes.APPLICATION_SUBRIP, it.data)) }
        assertEquals(listOf(1_000_000L to "First cue", 1_500_000L to "Second cue"), decoded)
    }

    @Test
    fun matroskaTextDecodesSsaAndVtt() {
        val ssa = "Dialogue: 0:00:00:00,0:00:02:50,1,0,Default,,0,0,0,,{\\i1}Hello{\\i0},\\Nworld".encodeToByteArray()
        assertEquals(2_500_000L to "Hello,\nworld", MatroskaText.decode(MimeTypes.TEXT_SSA, ssa))
        val vtt = "WEBVTT\n\n00:00:00.000 --> 00:00:01.250\nLine one\nLine two".encodeToByteArray()
        assertEquals(1_250_000L to "Line one\nLine two", MatroskaText.decode(MimeTypes.TEXT_VTT, vtt))
        assertEquals(null, MatroskaText.decode(MimeTypes.VIDEO_H264, vtt))
        val noDuration = "1\nbroken\ntext".encodeToByteArray()
        assertEquals(null, MatroskaText.decode(MimeTypes.APPLICATION_SUBRIP, noDuration))
    }

    /** Reads every sample of [demuxer]; returns how many came before the end or a clean failure. */
    private fun drainCorrupt(demuxer: Demuxer): Int {
        var samples = 0
        try {
            demuxer.prepare()
            while (demuxer.readSample() != null) samples++
        } catch (_: ParserException) {
            // A clean failure.
        } catch (_: EOFException) {
            // A clean failure.
        } catch (e: Throwable) {
            fail("corrupt.mkv threw ${e::class.simpleName}: ${e.message}", e)
        }
        return samples
    }

    @Test
    fun corruptMkvEndsCleanly() {
        // A valid header, a truncated body and noise. Its SeekHead places the Cues past the
        // truncation: as in Media3, the extractor seeks there at the first Cluster, finds the end
        // of the input and stops, after declaring the tracks.
        val demuxer = assertNotNull(Demuxer.create(DemuxFixtures.source("corrupt.mkv")))
        assertEquals(0, drainCorrupt(demuxer))
        assertEquals(
            setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO),
            demuxer.tracks.values
                .map { it.type }
                .toSet(),
        )
    }

    @Test
    fun corruptMkvWithoutCuesSeekReadsUpToTheCorruption() {
        val extractors = listOf("Matroska" to { MatroskaExtractor(MatroskaExtractor.FLAG_DISABLE_SEEK_FOR_CUES) })
        val demuxer = assertNotNull(Demuxer.create(DemuxFixtures.source("corrupt.mkv"), extractors))
        assertTrue(drainCorrupt(demuxer) > 0, "no sample before the corruption")
        assertFalse(assertNotNull(demuxer.seekMap).isSeekable)
    }

    @Test
    fun sniffRejectsOtherContainers() {
        val notMkv = ByteArray(2048) { (it * 31).toByte() }
        assertEquals(null, Demuxer.create(ByteArraySource(notMkv), listOf("Matroska" to { MatroskaExtractor() })))
    }
}
