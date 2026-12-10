package dev.nucleusframework.mediaplayer.engine.demuxed

import dev.nucleusframework.mediaplayer.demux.DemuxFixtures
import dev.nucleusframework.mediaplayer.demux.Demuxer
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MseRemuxerTest {
    private class Remuxed(
        val remuxer: MseRemuxer,
        val video: ByteArray,
        val audio: ByteArray,
    )

    private fun remux(name: String): Remuxed {
        val demuxer = assertNotNull(Demuxer.create(DemuxFixtures.source(name)))
        demuxer.prepare()
        val remuxer = MseRemuxer(demuxer.tracks.values)
        assertNull(remuxer.unsupported, name)
        val video = java.io.ByteArrayOutputStream()
        val audio = java.io.ByteArrayOutputStream()
        var initsSent = false

        fun write(segments: List<MseRemuxer.Segment>) {
            if (!initsSent && remuxer.ready) {
                remuxer.inits().forEach { (if (it.target == MseRemuxer.Target.VIDEO) video else audio).write(it.data) }
                initsSent = true
            }
            segments.forEach { (if (it.target == MseRemuxer.Target.VIDEO) video else audio).write(it.data) }
        }
        while (true) {
            val sample = demuxer.readSample() ?: break
            write(remuxer.offer(sample))
        }
        write(remuxer.flush())
        return Remuxed(remuxer, video.toByteArray(), audio.toByteArray())
    }

    @Test
    fun matroskaH264AacBecomesFragmentedMp4() {
        val r = remux("colors-6s.mkv")
        assertEquals("video/mp4; codecs=\"avc1.42c014\"", r.remuxer.videoWriter!!.mimeType)
        assertEquals("audio/mp4; codecs=\"mp4a.40.2\"", r.remuxer.audioWriter!!.mimeType)
        assertEquals(listOf("ftyp", "moov", "moof", "mdat"), topBoxes(r.video).take(4))
        assertDecodes(r.video, expectFrames = 6 * 30, "colors-6s.mkv video")
        assertDecodes(r.audio, expectFrames = null, "colors-6s.mkv audio")
    }

    @Test
    fun flvAndWebmRemux() {
        val flv = remux("colors-6s.flv")
        assertDecodes(flv.video, expectFrames = 6 * 30, "flv video")
        assertDecodes(flv.audio, expectFrames = null, "flv audio")

        val webm = remux("colors-6s.webm")
        assertTrue(
            webm.remuxer.videoWriter!!
                .mimeType
                .contains("vp09."),
        )
        assertEquals("audio/mp4; codecs=\"opus\"", webm.remuxer.audioWriter!!.mimeType)
        assertDecodes(webm.video, expectFrames = 6 * 30, "webm video")
        assertDecodes(webm.audio, expectFrames = null, "webm audio")
    }

    @Test
    fun audioOnlyContainers() {
        assertDecodes(remux("audio-only-3s.mka").audio, expectFrames = null, "mka")
        assertDecodes(remux("tone-4s.opus").audio, expectFrames = null, "opus")
        // Vorbis has no MSE form in MP4: the web plays it natively, or not at all.
        val demuxer = Demuxer.create(DemuxFixtures.source("tone-4s.ogg"))!!.also { it.prepare() }
        assertNotNull(MseRemuxer(demuxer.tracks.values).unsupported)
    }

    @Test
    fun keepsSubtitleCuesOfEveryTextTrack() {
        val r = remux("tracks-6s.mkv")
        val track = r.remuxer.textTracks.single()
        assertEquals(listOf("First cue"), r.remuxer.cuesAt(track.id, 1_500_000).map { it.text })
        assertTrue(r.remuxer.cuesAt(track.id, 2_500_000).isEmpty())
        assertEquals(listOf("Second cue"), r.remuxer.cuesAt(track.id, 4_000_000).map { it.text })
        assertEquals(2, r.remuxer.audioTracks.size)
    }

    @Test
    fun restartSkipsWhatWentOut() {
        val demuxer = Demuxer.create(DemuxFixtures.source("long-60s.mkv"))!!.also { it.prepare() }
        val remuxer = MseRemuxer(demuxer.tracks.values)
        val videoTimes = ArrayList<Long>()
        var fragments = 0
        while (fragments < 3) {
            val s = demuxer.readSample() ?: break
            fragments += remuxer.offer(s).count { it.target == MseRemuxer.Target.VIDEO }
        }
        // A read failed here: seek back and continue; no GOP may go out twice.
        demuxer.seekTo(remuxer.restart())
        repeat(2) {
            var out = emptyList<MseRemuxer.Segment>()
            while (out.none { it.target == MseRemuxer.Target.VIDEO }) out = remuxer.offer(demuxer.readSample()!!)
            out.filter { it.target == MseRemuxer.Target.VIDEO }.forEach { videoTimes += firstDecodeTime(it.data) }
        }
        assertTrue(videoTimes.zipWithNext().all { (a, b) -> b > a }, "$videoTimes")
        assertTrue(videoTimes.first() > 0)
    }

    private fun firstDecodeTime(fragment: ByteArray): Long {
        val at = indexOf(fragment, "tfdt".encodeToByteArray()) + 8
        return (0 until 8).fold(0L) { acc, i -> (acc shl 8) or (fragment[at + i].toLong() and 0xFF) }
    }

    private fun indexOf(
        data: ByteArray,
        pattern: ByteArray,
    ): Int = (0..data.size - pattern.size).first { i -> pattern.indices.all { data[i + it] == pattern[it] } }

    private fun topBoxes(data: ByteArray): List<String> {
        val out = ArrayList<String>()
        var at = 0
        while (at + 8 <= data.size) {
            val size = (0 until 4).fold(0) { acc, i -> (acc shl 8) or (data[at + i].toInt() and 0xFF) }
            out += data.copyOfRange(at + 4, at + 8).decodeToString()
            at += size
        }
        return out
    }

    /** With ffmpeg on the machine, decodes [data] completely and counts its video frames. */
    private fun assertDecodes(
        data: ByteArray,
        expectFrames: Int?,
        what: String,
    ) {
        assertTrue(data.size > 1000, what)
        val ffmpeg =
            listOf(
                "/opt/homebrew/bin/ffmpeg",
                "/usr/bin/ffmpeg",
                "/usr/local/bin/ffmpeg",
            ).firstOrNull { File(it).canExecute() }
                ?: return
        val file = File.createTempFile("mse", ".mp4").apply { writeBytes(data) }
        try {
            val process =
                ProcessBuilder(ffmpeg, "-v", "error", "-i", file.path, "-f", "null", "-")
                    .redirectErrorStream(true)
                    .start()
            val log = process.inputStream.bufferedReader().readText()
            process.waitFor(60, TimeUnit.SECONDS)
            assertEquals(0, process.exitValue(), "$what: $log")
            assertEquals("", log.trim(), what)
            if (expectFrames != null) {
                val probe =
                    ProcessBuilder(
                        ffmpeg.replace("ffmpeg", "ffprobe"),
                        "-v",
                        "error",
                        "-count_frames",
                        "-select_streams",
                        "v:0",
                        "-show_entries",
                        "stream=nb_read_frames",
                        "-of",
                        "csv=p=0",
                        file.path,
                    ).start()
                val frames =
                    probe.inputStream
                        .bufferedReader()
                        .readText()
                        .trim()
                        .toInt()
                assertEquals(expectFrames, frames, what)
            }
        } finally {
            file.delete()
        }
    }
}
