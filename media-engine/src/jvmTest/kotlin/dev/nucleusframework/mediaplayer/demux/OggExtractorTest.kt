package dev.nucleusframework.mediaplayer.demux

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The Ogg port on the shared fixtures. Expected values come from
 * `ffprobe -show_entries packet=pts,duration,size -of csv` and `-show_streams`.
 */
class OggExtractorTest {
    private class Expected(
        val name: String,
        val mime: String,
        val packetCount: Int,
        /** Sum of ffprobe's packet sizes (Vorbis samples carry 4 more bytes each, see below). */
        val totalBytes: Long,
        val durationUs: Long,
        /** The longest packet, the furthest a seek may land before its target. */
        val maxPacketUs: Long,
    )

    private val opus = Expected("tone-4s.opus", MimeTypes.AUDIO_OPUS, 201, 59_313, 4_006_500, 20_000)
    private val vorbis = Expected("tone-4s.ogg", MimeTypes.AUDIO_VORBIS, 189, 15_535, 4_000_000, 21_334)
    private val flac = Expected("tone-4s.oga", MimeTypes.AUDIO_FLAC, 47, 54_810, 4_000_000, 85_334)

    @Test
    fun opusFormatAndSamples() {
        val (demuxer, samples) = DemuxFixtures.samples(opus.name)
        assertEquals("Ogg", demuxer.containerName)
        val format = checkFormat(demuxer, opus)
        // Media3's layout: [OpusHead, pre-skip ns, seek pre-roll ns], the delays 8 bytes in native order.
        assertEquals(3, format.initializationData.size)
        val head = format.initializationData[0]
        assertEquals("OpusHead", head.copyOfRange(0, 8).decodeToString())
        assertEquals(19, head.size)
        assertEquals(6_500_000L, nativeLong(format.initializationData[1])) // 312 samples of pre-skip.
        assertEquals(80_000_000L, nativeLong(format.initializationData[2])) // 3840 samples.

        assertEquals(opus.packetCount, samples.size)
        assertEquals(opus.totalBytes, samples.sumOf { it.data.size.toLong() })
        assertEquals(listOf(455, 316, 304), samples.take(3).map { it.data.size })
        // 20 ms packets, from 0: the granules of the packets, not of the pages (no pre-skip shift).
        samples.forEachIndexed { i, sample -> assertEquals(i * 20_000L, sample.timeUs) }
        assertEquals(4_000_000L, samples.last().timeUs)
        assertTrue(samples.all { it.isKeyFrame })
    }

    @Test
    fun vorbisFormatAndSamples() {
        val (demuxer, samples) = DemuxFixtures.samples(vorbis.name)
        val format = checkFormat(demuxer, vorbis)
        // Media3's layout: [identification header, setup header].
        assertEquals(2, format.initializationData.size)
        val id = format.initializationData[0]
        assertEquals(30, id.size)
        assertEquals(1, id[0].toInt())
        assertEquals("vorbis", id.copyOfRange(1, 7).decodeToString())
        val setup = format.initializationData[1]
        assertEquals(5, setup[0].toInt())
        assertEquals("vorbis", setup.copyOfRange(1, 7).decodeToString())

        assertEquals(vorbis.packetCount, samples.size)
        // Media3 appends each packet's sample count (int32 LE) for its Vorbis decoder.
        assertEquals(vorbis.totalBytes + 4L * vorbis.packetCount, samples.sumOf { it.data.size.toLong() })
        assertEquals(listOf(163, 87, 82), samples.take(3).map { it.data.size })
        // The first packet yields no samples: ffprobe's -1024 is 0 here, then 1024-sample packets.
        assertEquals(listOf(0L, 0L, 21_333L), samples.take(3).map { it.timeUs })
        assertEquals(0, sampleCount(samples[0]))
        assertEquals(1024, sampleCount(samples[1]))
        assertEquals(191_488L * 1_000_000 / 48_000, samples.last().timeUs)
        assertTrue(samples.zipWithNext().all { (a, b) -> b.timeUs >= a.timeUs })
    }

    @Test
    fun flacFormatAndSamples() {
        val (demuxer, samples) = DemuxFixtures.samples(flac.name)
        val format = checkFormat(demuxer, flac)
        // Media3's layout: "fLaC" + the STREAMINFO block, flagged as the last metadata block.
        assertEquals(1, format.initializationData.size)
        val streamInfo = format.initializationData[0]
        assertEquals(42, streamInfo.size)
        assertEquals("fLaC", streamInfo.copyOfRange(0, 4).decodeToString())
        assertEquals(0x80, streamInfo[4].toInt() and 0xFF)
        assertEquals(C.ENCODING_PCM_16BIT, format.pcmEncoding)

        assertEquals(flac.packetCount, samples.size)
        assertEquals(flac.totalBytes, samples.sumOf { it.data.size.toLong() })
        assertEquals(listOf(1187, 1190, 1149), samples.take(3).map { it.data.size })
        samples.forEachIndexed { i, sample -> assertEquals(i * 4096L * 1_000_000 / 48_000, sample.timeUs) }
        assertEquals(188_416L * 1_000_000 / 48_000, samples.last().timeUs)
    }

    @Test
    fun seekToTheMiddle() = listOf(opus, vorbis, flac).forEach { checkSeek(it, 2_000_000) }

    @Test
    fun seekNearTheEnd() = listOf(opus, vorbis, flac).forEach { checkSeek(it, 3_950_000) }

    @Test
    fun seekToTheStartReplaysEverything() =
        listOf(opus, vorbis, flac).forEach { expected ->
            val (_, all) = DemuxFixtures.samples(expected.name)
            val demuxer = prepared(expected.name)
            demuxer.readSample()
            demuxer.readSample()
            demuxer.seekTo(0)
            val replay = generateSequence { demuxer.readSample() }.toList()
            assertEquals(all.size, replay.size, expected.name)
            all.zip(replay).forEach { (a, b) ->
                assertEquals(a.timeUs, b.timeUs, expected.name)
                assertContentEquals(a.data, b.data, expected.name)
            }
        }

    @Test
    fun seekBackwardsAfterReadingToTheEnd() {
        val demuxer = prepared(opus.name)
        while (demuxer.readSample() != null) Unit
        demuxer.seekTo(1_000_000)
        val first = assertNotNull(demuxer.readSample())
        assertTrue(first.timeUs in 1_000_000 - 2 * opus.maxPacketUs..1_000_000, "${first.timeUs}")
    }

    private fun checkFormat(
        demuxer: Demuxer,
        expected: Expected,
    ): Format {
        assertTrue(demuxer.tracksEnded)
        assertEquals(1, demuxer.tracks.size)
        val track = demuxer.tracks.getValue(0)
        assertEquals(C.TRACK_TYPE_AUDIO, track.type)
        val format = assertNotNull(track.format)
        assertEquals(MimeTypes.AUDIO_OGG, format.containerMimeType)
        assertEquals(expected.mime, format.sampleMimeType)
        assertEquals(2, format.channelCount)
        assertEquals(48_000, format.sampleRate)
        val seekMap = assertNotNull(demuxer.seekMap)
        assertTrue(seekMap.isSeekable)
        assertTrue(abs(seekMap.durationUs - expected.durationUs) <= 1_000, "${expected.name}: ${seekMap.durationUs}")
        return format
    }

    /**
     * Media3's contract: the seek lands on the packet holding the target, so the samples start at or
     * just before it, and they are the file's own packets from there on.
     */
    private fun checkSeek(
        expected: Expected,
        targetUs: Long,
    ) {
        val (_, all) = DemuxFixtures.samples(expected.name)
        val demuxer = prepared(expected.name)
        demuxer.seekTo(targetUs)
        val afterSeek = generateSequence { demuxer.readSample() }.toList()
        val first = afterSeek.first()
        // Opus timestamps after a seek follow the page granules, which include the 6.5 ms pre-skip.
        assertTrue(first.timeUs in targetUs - expected.maxPacketUs..targetUs, "${expected.name}: ${first.timeUs}")
        val start = all.size - afterSeek.size
        assertTrue(start > 0, expected.name)
        // A Vorbis packet's appended sample count may differ right after a seek (previous block unknown).
        assertContentEquals(
            all[start].data.copyOf(all[start].data.size - 4),
            first.data.copyOf(first.data.size - 4),
            expected.name,
        )
        afterSeek.drop(1).forEachIndexed {
            i,
            sample,
            ->
            assertContentEquals(all[start + 1 + i].data, sample.data, expected.name)
        }
        assertTrue(
            abs(all[start].timeUs - first.timeUs) <= 7_000,
            "${expected.name}: ${all[start].timeUs} vs ${first.timeUs}",
        )
    }

    private fun prepared(name: String): Demuxer {
        val demuxer = checkNotNull(Demuxer.create(DemuxFixtures.source(name)))
        demuxer.prepare()
        return demuxer
    }

    private fun nativeLong(bytes: ByteArray): Long = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).long

    private fun sampleCount(sample: DemuxedSample): Int =
        ByteBuffer.wrap(sample.data, sample.data.size - 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
}
