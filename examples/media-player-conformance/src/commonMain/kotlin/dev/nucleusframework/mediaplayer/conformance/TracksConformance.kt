package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.MediaTrack
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.VideoPlayerState
import kotlinx.coroutines.delay

/**
 * Tracks, on `hls-tracks.m3u8`: two video variants (320x240, 640x480, the same numbered frames),
 * two audio languages (en, fr) and English WebVTT subtitles whose cue at second s reads "en s"
 * from s + 0.1 to s + 0.9.
 */
internal val trackScenarios: List<PlayerConformance.Scenario> =
    listOf(
        PlayerConformance.Scenario("tracks-list") { tracksList(TRACKS) },
        PlayerConformance.Scenario("tracks-video-variant") { tracksVideoVariant(TRACKS) },
        PlayerConformance.Scenario("tracks-audio-language") { tracksAudioLanguage(TRACKS) },
        PlayerConformance.Scenario("tracks-subtitles") { tracksSubtitles(TRACKS) },
    )

private const val TRACKS = "hls-tracks.m3u8"
private const val TRACK_TIMEOUT_MS = 8_000L

private suspend fun Conformance.openedTracks(
    manifest: String,
    initial: InitialPlayerState = InitialPlayerState.PLAY,
): VideoPlayerState? {
    val uri = host.httpFixtureUri(manifest) ?: return null.also { skip("no HTTP server") }
    val p = player()
    p.openUri(uri, initial)
    awaitTrue(OPEN_TIMEOUT_MS, "$manifest opens (error=${p.error})") { p.hasMedia || p.error != null }
    check(p.error == null) { "$manifest failed to open: ${p.error}" }
    awaitTrue(TRACK_TIMEOUT_MS, "tracks are reported (${p.tracks})") {
        p.tracks.count { it.type == TrackType.AUDIO } >= 2 &&
            (host.noEmbeddedSubtitles || p.tracks.any { it.type == TrackType.TEXT })
    }
    return p
}

private fun VideoPlayerState.of(type: TrackType): List<MediaTrack> = tracks.filter { it.type == type }

/**
 * Media Foundation adapts an HLS stream's variants by itself and shows none of them to an
 * IMFMediaEngine: one video track (the variant on screen), and no variant to choose.
 */
private val ConformanceHost.hidesVideoVariants: Boolean get() = platform == "windows"

/**
 * The tracks of [manifest]: two video variants (320x240, 640x480, the same numbered frames), two
 * audio languages (en, fr) and English subtitles whose cue at second s reads "en s" from s + 0.1
 * to s + 0.9.
 */
internal suspend fun Conformance.tracksList(manifest: String) {
    val p = openedTracks(manifest) ?: return
    val video = p.of(TrackType.VIDEO)
    val audio = p.of(TrackType.AUDIO)
    val text = p.of(TrackType.TEXT)
    metrics +=
        "tracks=${p.tracks.joinToString { "${it.type}:${it.language ?: ""}:${it.width}x${it.height}:${it.selected}" }}"
    if (host.hidesVideoVariants) {
        notes += "DEVIATION Media Foundation shows one video track for an adaptive stream"
        check(video.size == 1 && video.single().selected) { "one video track, the one on screen: $video" }
    } else {
        check(video.map { it.height }.toSet() == setOf(240, 480)) { "video variants $video" }
    }
    check(audio.mapNotNull { it.language?.take(2) }.toSet() == setOf("en", "fr")) { "audio languages $audio" }
    check(audio.count { it.selected } == 1 && audio.single { it.selected }.language?.startsWith("en") == true) {
        "English plays by default: $audio"
    }
    if (host.noEmbeddedSubtitles) {
        check(text.isEmpty()) { "no subtitle tracks offered on Windows: $text" }
    } else {
        check(text.any { it.language?.startsWith("en") == true }) { "English subtitles $text" }
    }
    check(text.none { it.selected }) { "no subtitles by default: $text" }
    check(p.cues.isEmpty()) { "no cues without subtitles: ${p.cues}" }
}

/**
 * AVPlayer only lets an app cap its adaptation (`preferredMaximumResolution`,
 * `preferredPeakBitRate`): a variant chosen is the highest it may play, and it moves up to it by
 * itself, not on request (a 6 s stream fully buffered at 320x240 stays there).
 */
private val ConformanceHost.capsVideoVariants: Boolean get() = platform == "macos" || platform.startsWith("ios")

internal suspend fun Conformance.tracksVideoVariant(manifest: String) {
    if (host.hidesVideoVariants) return skip("DEVIATION Media Foundation chooses the variant itself")
    if (host.capsVideoVariants) return tracksVideoVariantCapped(manifest)
    val p = openedTracks(manifest) ?: return
    val large = p.of(TrackType.VIDEO).single { it.height == 480 }
    p.selectTrack(large)
    val ms = awaitTrue(TRACK_TIMEOUT_MS, "the 640x480 variant plays (${p.videoSize()})") { p.metadata.width == 640 }
    metric("variant-switch", ms, TRACK_TIMEOUT_MS)
    awaitTrue(TRACK_TIMEOUT_MS, "the variant is reported selected") {
        p.of(TrackType.VIDEO).single { it.height == 480 }.selected
    }
    expectAdvancing(p, "playback after the switch")
    check(p.isPlaying && p.error == null) { "plays on after the switch: ${p.error}" }
}

/** Where a variant is a cap: the small one keeps playback at its size, and is the one reported. */
private suspend fun Conformance.tracksVideoVariantCapped(manifest: String) {
    notes += "DEVIATION AVPlayer caps its adaptation at a chosen variant, it does not switch to it on request"
    val p = openedTracks(manifest) ?: return
    val small = p.of(TrackType.VIDEO).single { it.height == 240 }
    p.selectTrack(small)
    awaitTrue(TRACK_TIMEOUT_MS, "the 320x240 variant is reported selected") {
        p.of(TrackType.VIDEO).single { it.height == 240 }.selected
    }
    expectAdvancing(p, "playback after the choice")
    check(p.metadata.width == 320) { "capped at 320x240, plays ${p.videoSize()}" }
    val large = p.of(TrackType.VIDEO).single { it.height == 480 }
    p.selectTrack(large)
    awaitTrue(TRACK_TIMEOUT_MS, "the 640x480 variant is reported selected") {
        p.of(TrackType.VIDEO).single { it.height == 480 }.selected
    }
    check(p.isPlaying && p.error == null) { "plays on after the choice: ${p.error}" }
}

private fun VideoPlayerState.videoSize(): String = "${metadata.width}x${metadata.height}"

/**
 * Media Foundation's HLS source lists an HLS stream's alternate audio renditions and accepts a
 * selection (S_OK) but keeps playing the default one, seek or not.
 */
private val ConformanceHost.ignoresAudioRenditions: Boolean get() = platform == "windows"

internal suspend fun Conformance.tracksAudioLanguage(manifest: String) {
    if (host.ignoresAudioRenditions) return skip("DEVIATION Media Foundation keeps the default audio rendition")
    val p = openedTracks(manifest) ?: return
    val french = p.of(TrackType.AUDIO).first { it.language?.startsWith("fr") == true }
    p.selectTrack(french)
    awaitTrue(TRACK_TIMEOUT_MS, "French is reported selected (${p.of(TrackType.AUDIO)})") {
        p.of(TrackType.AUDIO).let { a -> a.single { it.selected }.language?.startsWith("fr") == true }
    }
    expectAdvancing(p, "playback after the switch")
    check(p.isPlaying && p.error == null) { "plays on after the switch: ${p.error}" }
}

/**
 * Media Foundation's timed text (IMFTimedText) delivered an HLS WebVTT track's cues about one run
 * in two, whatever the selection did (by id or language, re-seek, serialized reports), and its
 * notifications destabilised the engine: subtitles carried by a stream are not offered on Windows.
 */
private val ConformanceHost.noEmbeddedSubtitles: Boolean get() = platform == "windows"

internal suspend fun Conformance.tracksSubtitles(manifest: String) {
    if (host.noEmbeddedSubtitles) return skip("DEVIATION no subtitles carried by the stream on Windows")
    val p = openedTracks(manifest, InitialPlayerState.PAUSE) ?: return
    val english = p.of(TrackType.TEXT).first { it.language?.startsWith("en") == true }
    p.selectTrack(english)
    awaitTrue(TRACK_TIMEOUT_MS, "the subtitles are reported selected") { p.of(TrackType.TEXT).any { it.selected } }
    for ((at, expected) in listOf(
        2.5 to listOf("en 2"),
        3.95 to emptyList(),
        4.5 to listOf("en 4"),
        0.5 to listOf("en 0"),
    )) {
        p.seekTo(sliderFor(p, at))
        awaitTrue(TRACK_TIMEOUT_MS, "cues at ${ms(at)} are $expected (got ${p.cues})") { p.cues == expected }
        delay(SETTLE_MS)
        check(p.cues == expected) { "cues at ${ms(at)} stay $expected, got ${p.cues}" }
    }
    p.clearTrackSelection(TrackType.TEXT)
    check(p.cues.isEmpty()) { "no cues once the subtitles are off, got ${p.cues}" }
    p.seekTo(sliderFor(p, 2.5))
    delay(SETTLE_MS * 2)
    check(p.cues.isEmpty()) { "still no cues on a cue's time, got ${p.cues}" }
}
