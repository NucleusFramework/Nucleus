package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.MediaChapter
import dev.nucleusframework.mediaplayer.MediaDataSource
import dev.nucleusframework.mediaplayer.MediaDataSources
import dev.nucleusframework.mediaplayer.SeekMode
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.VideoFrame
import dev.nucleusframework.mediaplayer.VideoPlayerError
import dev.nucleusframework.mediaplayer.VideoPlayerState
import kotlinx.coroutines.yield
import kotlin.math.roundToInt

/**
 * The API of #1069: chapters, frame capture, network stats, the key-frame-then-exact seek, an
 * app's own data source, the codecs Windows decodes itself, a refused audio track, and the codec
 * error that names its codec and the remedy.
 */
internal val mediaApiScenarios: List<PlayerConformance.Scenario> =
    listOf(
        PlayerConformance.Scenario("chapters") { chapters() },
        PlayerConformance.Scenario("capture-frame") { captureFrame("colors-6s.mp4") },
        PlayerConformance.Scenario("mkv-capture-frame") { captureFrame("colors-6s.mkv") },
        PlayerConformance.Scenario("stats-network") { networkStats("long-60s.mp4") },
        PlayerConformance.Scenario("mkv-stats-network") { networkStats("long-60s.mkv") },
        PlayerConformance.Scenario("seek-key-frame-then-exact") { keyFrameThenExact("long-60s.mp4") },
        PlayerConformance.Scenario("mkv-seek-key-frame-then-exact") { keyFrameThenExact("long-60s.mkv") },
        PlayerConformance.Scenario("data-source") { dataSource("colors-6s.mp4") },
        PlayerConformance.Scenario("mkv-data-source") { dataSource("colors-6s.mkv") },
        PlayerConformance.Scenario("codec-mpeg4") { codecPlays("colors-6s-mpeg4.mkv", "MPEG-4 Part 2") },
        PlayerConformance.Scenario("codec-mpeg2") { codecPlays("colors-6s-mpeg2.mkv", "MPEG-2") },
        PlayerConformance.Scenario("codec-vc1") { codecPlays("colors-2s-vc1.mkv", "VC-1", lastSecond = 1.5) },
        PlayerConformance.Scenario("codec-hevc") { codecPlays("colors-6s-hevc.mkv", "HEVC") },
        PlayerConformance.Scenario("refused-audio-track") { refusedAudioTrack() },
        PlayerConformance.Scenario("codec-missing-remedy") { codecMissingRemedy() },
    )

/** Where the demuxed engine (or the web's MSE remuxer) plays Matroska: chapters come from it. */
private val ConformanceHost.readsMatroska: Boolean
    get() = platform == "macos" || platform == "windows" || platform.startsWith("ios") || platform == "wasm-browser"

private suspend fun Conformance.chapters() {
    if (!host.readsMatroska) return skip("DEVIATION no Matroska chapters on ${host.platform}")
    val p = opened("chapters-6s.mkv", InitialPlayerState.PAUSE)
    val expected =
        listOf(
            MediaChapter("Red and green", 0, 2_000),
            MediaChapter("Blue and yellow", 2_000, 4_000),
            MediaChapter("Magenta and cyan", 4_000, 6_000),
        )
    awaitTrue(
        OPEN_TIMEOUT_MS,
        "the chapters are reported (${p.playback.chapters})",
    ) { p.playback.chapters.isNotEmpty() }
    check(p.playback.chapters == expected) { "chapters ${p.playback.chapters}, expected $expected" }
    p.openUri(host.fixtureUri("colors-6s.mkv"), InitialPlayerState.PAUSE)
    awaitTrue(OPEN_TIMEOUT_MS, "the next media opens") { p.hasMedia && p.playback.chapters.isEmpty() }
}

/** Where [VideoPlayerState.playback]'s captureFrame reads a frame back. */
private val ConformanceHost.capturesFrames: Boolean
    get() = platform == "windows" || platform.startsWith("android") || platform == "wasm-browser"

/** [frame] read like a screen capture: the video fills it, no letterbox. */
private fun VideoFrame.asDisplayed(): DisplayedVideo =
    DisplayedVideo { fx, fy ->
        val x = (fx * (width - 1)).roundToInt().coerceIn(0, width - 1)
        val y = (fy * (height - 1)).roundToInt().coerceIn(0, height - 1)
        pixels[y * width + x] and 0xFFFFFF
    }

private suspend fun Conformance.captureFrame(fixture: String) {
    if (fixture.endsWith(".mkv") && !host.readsMatroska) return skip("mkv not verified on ${host.platform} yet")
    val p = opened(fixture, InitialPlayerState.PAUSE)
    for (target in listOf(0.0, 2.5, 4.2)) {
        p.seekTo(sliderFor(p, target))
        expectFrame(p, frameAt(target), "frame of ${ms(target)}")
        var frame: VideoFrame? = null
        awaitTrue(
            FRAME_TIMEOUT_MS,
            "the captured frame is frame ${frameAt(target)} (${frame?.asDisplayed()?.frameIndex()})",
        ) {
            frame = p.playback.captureFrame()
            if (frame == null && !host.capturesFrames) return@awaitTrue true
            frame?.asDisplayed()?.frameIndex() == frameAt(target)
        }
        val f = frame ?: return skip("DEVIATION no frame capture on ${host.platform}")
        check(f.width == p.metadata.width && f.height == p.metadata.height) {
            "captured at the video's size: ${f.width}x${f.height}, video ${p.metadata.width}x${p.metadata.height}"
        }
        val segment = f.asDisplayed().segment()
        check(segment == target.toInt()) { "captured segment $segment at ${ms(target)}" }
    }
}

private suspend fun Conformance.networkStats(fixture: String) {
    if (fixture.endsWith(".mkv") && !host.readsMatroska) return skip("mkv not verified on ${host.platform} yet")
    val uri = host.httpFixtureUri(fixture) ?: return skip("no HTTP server")
    val p = player()
    p.openUri(uri)
    awaitTrue(OPEN_TIMEOUT_MS, "$fixture opens over HTTP (${p.error})") { p.hasMedia || p.error != null }
    check(p.error == null) { "$fixture failed: ${p.error}" }
    expectAdvancing(p, "playback")
    try {
        awaitTrue(STATS_TIMEOUT_MS, "bytes are counted (${p.stats})") { p.stats.bytesReceived > 0 }
    } catch (e: AssertionError) {
        // The element (the web's native playback), AVFoundation and GStreamer count no bytes.
        if (host.platform == "windows" || host.platform.startsWith("android") || fixture.endsWith(".mkv")) throw e
        return skip("DEVIATION no network bytes for $fixture on ${host.platform}")
    }
    awaitTrue(STATS_TIMEOUT_MS, "a download speed is estimated (${p.stats})") { p.stats.downloadBitsPerSecond > 0 }
    val s = p.stats
    metrics += "bytes=${s.bytesReceived} speed=${s.downloadBitsPerSecond}bit/s"
    check(s.bytesReceived <= FIXTURE_LONG_BYTES * 2) { "at most the file (twice, re-reads): ${s.bytesReceived}" }
    // A local file counts nothing (the web has none: its fixtures are the HTTP ones).
    val local = host.fixtureUri(fixture)
    if (local == uri) return
    p.openUri(local, InitialPlayerState.PAUSE)
    awaitTrue(OPEN_TIMEOUT_MS, "the local file opens") { p.hasMedia }
    check(p.stats.bytesReceived == 0L) { "a local file downloads nothing: ${p.stats}" }
}

private suspend fun Conformance.keyFrameThenExact(fixture: String) {
    if (fixture.endsWith(".mkv") && !host.readsMatroska) return skip("mkv not verified on ${host.platform} yet")
    val p = opened(fixture, InitialPlayerState.PAUSE)
    p.seekMode = SeekMode.KEY_FRAME_THEN_EXACT
    // The key frame first (every 3 s), then the exact frame: what stays is the exact one.
    for (target in listOf(4.0, 10.4, 1.2, 31.6)) {
        p.seekTo(sliderFor(p, target))
        check(exactly(p.currentTime, target)) { "seekTo($target) reports ${ms(p.currentTime)} at once" }
        expectFrame(p, frameAt(target), "frame of ${ms(target)} once refined")
        awaitTrue(SEEK_TIMEOUT_MS, "the position is the target ${ms(target)} (${ms(p.currentTime)})") {
            exactly(p.currentTime, target)
        }
        expectStill(p, "paused after the seek to ${ms(target)}")
    }
    p.play()
    expectAdvancing(p, "playback")
    p.seekTo(sliderFor(p, 20.0))
    awaitTrue(SEEK_TIMEOUT_MS, "plays on from 20000ms (${ms(p.currentTime)})") {
        p.currentTime >= 20.0 && p.currentTime < 21.0
    }
    expectAdvancing(p, "playback after the seek")
    check(p.error == null) { "no error: ${p.error}" }
}

/** A [MediaDataSource] over [bytes], yielding on every read as a real source would suspend. */
private class BytesSource(
    private val bytes: ByteArray,
) : MediaDataSource {
    var closed = false
    var reads = 0

    override val size: Long get() = bytes.size.toLong()

    override suspend fun read(
        position: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        yield()
        reads++
        if (position >= bytes.size) return -1
        val n = minOf(length.toLong(), bytes.size - position).toInt()
        bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + n)
        return n
    }

    override fun close() {
        closed = true
    }
}

private suspend fun Conformance.dataSource(fixture: String) {
    if (fixture.endsWith(".mkv") && !host.readsMatroska) return skip("mkv not verified on ${host.platform} yet")
    val bytes = host.fixtureBytes(fixture) ?: return skip("no fixture bytes on ${host.platform}")
    val source = BytesSource(bytes)
    val uri = MediaDataSources.register(source, fixture)
    try {
        val p = player()
        p.openUri(uri, InitialPlayerState.PAUSE)
        awaitTrue(OPEN_TIMEOUT_MS, "$uri opens (${p.error})") { p.hasMedia || p.error != null }
        check(p.error == null) { "$uri failed: ${p.error}" }
        check(source.reads > 0) { "the app's source was read" }
        expectFrame(p, 0, "first frame")
        p.seekTo(sliderFor(p, 4.2))
        expectFrame(p, frameAt(4.2), "frame of 4200ms")
        p.play()
        expectAdvancing(p, "playback")
    } finally {
        MediaDataSources.unregister(uri)
    }
    check(source.closed) { "unregister closes the source" }
}

/** Opens [fixture] ([codec] video): plays frame-exact, or fails with a `CodecError` naming [codec]. */
private suspend fun Conformance.codecPlays(
    fixture: String,
    codec: String,
    lastSecond: Double = 4.2,
) {
    val p = player()
    p.openUri(host.fixtureUri(fixture), InitialPlayerState.PAUSE)
    awaitTrue(OPEN_TIMEOUT_MS, "$fixture opens or fails (${p.error})") { p.hasMedia || p.error != null }
    when (val error = p.error) {
        null -> Unit
        is VideoPlayerError.CodecError -> {
            check(error.codec == null || error.codec == codec) { "the error names $codec: $error" }
            if (error.codec == null) notes += "DEVIATION the CodecError names no codec on ${host.platform}"
            return skip("no $codec decoder on ${host.platform}: $error")
        }
        else ->
            return if (host.platform == "windows") {
                throw AssertionError("$fixture: ${p.error}")
            } else {
                skip("$fixture on ${host.platform}: $error")
            }
    }
    expectFrame(p, 0, "first frame")
    p.seekTo(sliderFor(p, lastSecond))
    expectFrame(p, frameAt(lastSecond), "frame of ${ms(lastSecond)}")
    p.seekTo(sliderFor(p, 0.5))
    expectFrame(p, frameAt(0.5), "frame of 500ms")
    p.play()
    expectAdvancing(p, "playback")
    val video = p.tracks.firstOrNull { it.type == TrackType.VIDEO }
    video?.codec?.let { check(it == codec) { "the video track's codec is $codec: $video" } }
}

private suspend fun Conformance.refusedAudioTrack() {
    if (!host.readsMatroska && !host.platform.startsWith("android")) {
        return skip("mkv not verified on ${host.platform} yet")
    }
    val p = opened("dts-6s.mkv")
    awaitTrue(OPEN_TIMEOUT_MS, "two audio tracks (${p.tracks})") { p.tracks.count { it.type == TrackType.AUDIO } == 2 }
    val audio = p.tracks.filter { it.type == TrackType.AUDIO }
    metrics += "audio=${audio.joinToString { "${it.label}:${it.codec}:${it.isSupported}:${it.selected}" }}"
    val dts = audio.single { it.label == "DTS" }
    val aac = audio.single { it.label == "AAC" }
    dts.codec?.let { check(it == "DTS") { "the DTS track's codec: $dts" } }
    aac.codec?.let { check(it == "AAC") { "the AAC track's codec: $aac" } }
    if (dts.isSupported) {
        notes += "the platform decodes DTS: the default track plays"
        check(dts.selected) { "the default DTS track plays: $audio" }
    } else {
        check(aac.selected && aac.isSupported) { "the AAC track plays in place of the refused DTS one: $audio" }
        check(!dts.selected) { "the refused track is not selected: $audio" }
    }
    expectAdvancing(p, "playback")
    check(p.error == null) { "no error: ${p.error}" }
}

/**
 * Windows with `NUCLEUS_MEDIA_MISSING_CODECS=HEVC` (the desktop runner sets it): the HEVC file
 * fails with a `CodecError` naming HEVC, offering the Store extensions (free first).
 */
private suspend fun Conformance.codecMissingRemedy() {
    if ("HEVC" !in host.simulatedMissingCodecs) return skip("no missing codec simulated on ${host.platform}")
    val p = player()
    p.openUri(host.fixtureUri("colors-6s-hevc.mkv"), InitialPlayerState.PAUSE)
    awaitTrue(OPEN_TIMEOUT_MS, "the HEVC file fails (${p.error})") { p.error != null }
    val error = p.error as? VideoPlayerError.CodecError ?: throw AssertionError("a CodecError: ${p.error}")
    check(error.codec == "HEVC") { "the error names HEVC: $error" }
    check(error.remedies.isNotEmpty()) { "a remedy is offered: $error" }
    check(error.remedies.first().isFree && error.remedies.all { it.codec == "HEVC" }) {
        "the free extension first, all for HEVC: ${error.remedies}"
    }
    metrics += "remedies=${error.remedies}"
    expectTrace(p, "loading", "error:CodecError")
}

private const val STATS_TIMEOUT_MS = 10_000L
private const val FIXTURE_LONG_BYTES = 1_400_000L
