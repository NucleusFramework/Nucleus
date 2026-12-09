package dev.nucleusframework.mediaplayer.demux

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The FLV port on the shared fixtures. Expected values come from
 * `ffprobe -show_entries packet=stream_index,pts,dts,flags,size` and `-show_entries stream`.
 */
class FlvExtractorTest {
    @Test
    fun colorsHasAvcAndAacTracks() {
        val (demuxer, samples) = DemuxFixtures.samples("colors-6s.flv")
        assertEquals("FLV", demuxer.containerName)
        assertEquals(setOf(AUDIO, VIDEO), demuxer.tracks.keys)

        val video = assertNotNull(demuxer.tracks.getValue(VIDEO).format)
        assertEquals(C.TRACK_TYPE_VIDEO, demuxer.tracks.getValue(VIDEO).type)
        assertEquals(MimeTypes.VIDEO_FLV, video.containerMimeType)
        assertEquals(MimeTypes.VIDEO_H264, video.sampleMimeType)
        assertEquals(320, video.width)
        assertEquals(240, video.height)
        assertEquals(30f, video.frameRate)
        assertEquals(2, video.initializationData.size) // SPS, PPS
        video.initializationData.forEach { assertTrue(it.startsWithStartCode()) }

        val audio = assertNotNull(demuxer.tracks.getValue(AUDIO).format)
        assertEquals(C.TRACK_TYPE_AUDIO, demuxer.tracks.getValue(AUDIO).type)
        assertEquals(MimeTypes.AUDIO_AAC, audio.sampleMimeType)
        assertEquals("mp4a.40.2", audio.codecs)
        assertEquals(48_000, audio.sampleRate)
        assertEquals(2, audio.channelCount)

        val seekMap = assertNotNull(demuxer.seekMap)
        assertTrue(seekMap.isSeekable)
        assertEquals(6_016_000L, seekMap.durationUs)

        checkTrack(samples, VIDEO, count = 180, firstUs = 0, lastUs = 5_967_000, keyFramesUs = listOf(0, 3_000_000))
        checkTrack(samples, AUDIO, count = 282, firstUs = 0, lastUs = 5_995_000, keyFramesUs = null)
    }

    @Test
    fun videoOnly() {
        val (demuxer, samples) = DemuxFixtures.samples("video-only-3s.flv")
        assertEquals(setOf(VIDEO), demuxer.tracks.keys)
        val video = assertNotNull(demuxer.tracks.getValue(VIDEO).format)
        assertEquals(320, video.width)
        assertEquals(180, video.height)
        assertEquals(30f, video.frameRate)
        checkTrack(samples, VIDEO, count = 90, firstUs = 0, lastUs = 2_967_000, keyFramesUs = listOf(0))
    }

    @Test
    fun portrait() {
        val (demuxer, samples) = DemuxFixtures.samples("portrait-2s.flv")
        val video = assertNotNull(demuxer.tracks.getValue(VIDEO).format)
        assertEquals(240, video.width)
        assertEquals(320, video.height)
        assertEquals(30f, video.frameRate)
        checkTrack(samples, VIDEO, count = 60, firstUs = 0, lastUs = 1_967_000, keyFramesUs = listOf(0))
        checkTrack(samples, AUDIO, count = 94, firstUs = 0, lastUs = 1_984_000, keyFramesUs = null)
    }

    @Test
    fun longIsSeekableOnItsKeyFrameIndex() {
        val (demuxer, samples) = DemuxFixtures.samples("long-60s.flv")
        val seekMap = assertNotNull(demuxer.seekMap)
        assertTrue(seekMap.isSeekable)
        assertEquals(60_010_000L, seekMap.durationUs)
        checkTrack(
            samples,
            VIDEO,
            count = 1800,
            firstUs = 0,
            lastUs = 59_967_000,
            keyFramesUs = (0 until 20).map { it * 3_000_000L },
        )
        checkTrack(samples, AUDIO, count = 2813, firstUs = 0, lastUs = 59_989_000, keyFramesUs = null)

        for ((target, expected) in listOf(42_000_000L to 42_000_000L, 44_000_000L to 42_000_000L, 1_000_000L to 0L)) {
            assertEquals(expected, demuxer.seekTo(target), "seekTo($target)")
            val next = generateSequence { demuxer.readSample() }.first { it.trackId == VIDEO }
            assertTrue(next.isKeyFrame, "seekTo($target): next video sample is a key frame")
            assertEquals(expected, next.timeUs, "seekTo($target): next video sample time")
            assertTrue(next.data.startsWithStartCode())
        }
    }

    private fun checkTrack(
        samples: List<DemuxedSample>,
        trackId: Int,
        count: Int,
        firstUs: Long,
        lastUs: Long,
        keyFramesUs: List<Long>?,
    ) {
        val track = samples.filter { it.trackId == trackId }
        assertEquals(count, track.size, "track $trackId sample count")
        assertEquals(firstUs, track.first().timeUs, "track $trackId first time")
        assertEquals(lastUs, track.last().timeUs, "track $trackId last time")
        if (keyFramesUs == null) {
            assertTrue(track.all { it.isKeyFrame }, "track $trackId: every audio sample is a key frame")
        } else {
            assertEquals(keyFramesUs, track.filter { it.isKeyFrame }.map { it.timeUs }, "track $trackId key frames")
            // H.264 in Annex B: every sample is a run of start-code-prefixed NAL units.
            track.forEach { assertTrue(it.data.isAnnexB(), "track $trackId at ${it.timeUs}: not Annex B") }
        }
    }

    private fun ByteArray.startsWithStartCode(): Boolean =
        size > 4 && this[0].toInt() == 0 && this[1].toInt() == 0 && this[2].toInt() == 0 && this[3].toInt() == 1

    /** Walks the NAL units as 4-byte start codes followed by bodies with no start code inside. */
    private fun ByteArray.isAnnexB(): Boolean {
        if (!startsWithStartCode()) return false
        val units = NalUnitUtil.splitAnnexB(this)
        return units.isNotEmpty() && units.all { !it.isEmpty() }
    }

    private companion object {
        // FLV track ids are the tag types.
        const val AUDIO = 8
        const val VIDEO = 9
    }
}
