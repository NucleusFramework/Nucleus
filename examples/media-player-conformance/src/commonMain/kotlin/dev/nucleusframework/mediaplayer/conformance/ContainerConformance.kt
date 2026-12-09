package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.MediaTrack
import dev.nucleusframework.mediaplayer.TrackType
import dev.nucleusframework.mediaplayer.VideoPlayerError
import dev.nucleusframework.mediaplayer.VideoPlayerState
import kotlinx.coroutines.delay

/**
 * The core scenarios again on the containers the OS players refuse (Matroska / WebM, Ogg, FLV),
 * which Apple platforms and Windows play through the demuxed engine: the same checks and expected values, the
 * fixtures remuxed (`gen_containers.sh`, same streams, same frames) in place of the MP4 ones.
 */
private class Container(
    val prefix: String,
    val remap: Map<String, String>,
    val scenarios: List<String>,
    /** A fixture whose codec the platform may lack (VP9 on iOS): the scenarios skip when it fails with `CodecError`. */
    val codecProbe: String? = null,
)

private fun remuxed(
    extension: String,
    vararg names: String,
): Map<String, String> = names.associate { "$it.mp4" to "$it.$extension" }

private val CONTAINERS =
    listOf(
        Container(
            prefix = "mkv",
            remap =
                remuxed("mkv", "colors-6s", "long-60s", "video-only-3s", "portrait-2s", "corrupt", "does-not-exist") +
                    ("audio-only-3s.m4a" to "audio-only-3s.mka"),
            scenarios =
                listOf(
                    "open-plays",
                    "open-paused-shows-first-frame",
                    "seek-paused-frame-exact",
                    "seek-storm-frame-exact",
                    "seek-playing",
                    "pause-freezes-position",
                    "play-pause-latency",
                    "end-stops-once",
                    "loop-restarts",
                    "rate",
                    "clock-drift",
                    "audio-only",
                    "portrait",
                    "missing-file",
                    "corrupt-file",
                    "reopen-replaces",
                    "stop-rewinds",
                    "restart-after-end",
                    "dispose-while-loading",
                    "dispose-while-playing",
                    "long-seek-frame-exact",
                    "recover-after-error",
                    "position-cadence",
                    "audio-format-aac",
                ),
        ),
        Container(
            prefix = "flv",
            remap = remuxed("flv", "colors-6s", "long-60s", "video-only-3s", "portrait-2s"),
            scenarios =
                listOf(
                    "open-plays",
                    "open-paused-shows-first-frame",
                    "seek-paused-frame-exact",
                    "seek-playing",
                    "end-stops-once",
                    "loop-restarts",
                    "portrait",
                    "long-seek-frame-exact",
                ),
        ),
        Container(
            prefix = "webm",
            remap = remuxed("webm", "colors-6s"),
            scenarios =
                listOf(
                    "open-plays",
                    "open-paused-shows-first-frame",
                    "seek-paused-frame-exact",
                    "stop-rewinds",
                ),
            codecProbe = "colors-6s.webm",
        ),
        Container(
            prefix = "ogg",
            remap = mapOf("tone-4s.mp3" to "tone-4s.opus", "tone-4s.flac" to "tone-4s.oga"),
            scenarios = listOf("audio-format-mp3", "audio-format-flac"),
        ),
    )

/** `<container>-<scenario>` for each scenario of [base] a container runs; Ogg's audio ones are named after their codec. */
internal fun containerScenarios(base: List<PlayerConformance.Scenario>): List<PlayerConformance.Scenario> =
    CONTAINERS.flatMap { container ->
        container.scenarios.map { name ->
            val scenario = base.first { it.name == name }
            val renamed =
                when (name) {
                    "audio-format-mp3" -> "audio-format-opus"
                    "audio-format-flac" -> "audio-format-flac"
                    else -> name
                }
            PlayerConformance.Scenario("${container.prefix}-$renamed") {
                val probe = container.codecProbe
                if (!host.playsDemuxed) {
                    skip("${container.prefix} not verified on ${host.platform} yet")
                } else if (probe != null && codecMissing(probe)) {
                    skip("no decoder for $probe's codec on ${host.platform} (CodecError, as the contract wants)")
                } else {
                    inContainer(container.remap) { scenario.run(this) }
                }
            }
        }
    } + mkvTrackScenarios

/** The platforms these scenarios were run on: the demuxed engine (Apple, Windows), the web's MSE remuxer. */
private val ConformanceHost.playsDemuxed: Boolean
    get() = platform == "macos" || platform == "windows" || platform.startsWith("ios") || platform == "wasm-browser"

/**
 * Tracks of a Matroska file (`tracks-6s.mkv`): English (default) and French AAC, an English
 * SubRip track whose cues are "First cue" 1.0–2.0 s and "Second cue" 3.0–4.5 s.
 */
private val mkvTrackScenarios =
    listOf(
        PlayerConformance.Scenario("mkv-tracks-audio-language") {
            if (!host.playsDemuxed) return@Scenario skip("mkv not verified on ${host.platform} yet")
            val p = opened(TRACKS_MKV)
            awaitTrue(OPEN_TIMEOUT_MS, "two audio tracks (${p.tracks})") { p.audioTracks().size == 2 }
            val audio = p.audioTracks()
            check(audio.single { it.selected }.language?.startsWith("en") == true) { "English is the default: $audio" }
            check(audio.any { it.language?.startsWith("fr") == true }) { "a French track: $audio" }
            p.selectTrack(audio.first { it.language?.startsWith("fr") == true })
            awaitTrue(OPEN_TIMEOUT_MS, "French is reported selected (${p.audioTracks()})") {
                p
                    .audioTracks()
                    .single { it.selected }
                    .language
                    ?.startsWith("fr") == true
            }
            expectAdvancing(p, "playback after the switch")
            check(p.isPlaying && p.error == null) { "plays on after the switch: ${p.error}" }
        },
        PlayerConformance.Scenario("mkv-tracks-subtitles") {
            if (!host.playsDemuxed) return@Scenario skip("mkv not verified on ${host.platform} yet")
            val p = opened(TRACKS_MKV, InitialPlayerState.PAUSE)
            val text = p.tracks.filter { it.type == TrackType.TEXT }
            check(text.any { it.language?.startsWith("en") == true }) { "English subtitles: $text" }
            check(text.none { it.selected } && p.cues.isEmpty()) { "no subtitles by default: $text ${p.cues}" }
            p.selectTrack(text.first())
            for ((at, expected) in listOf(
                1.5 to listOf("First cue"),
                2.5 to emptyList(),
                3.5 to listOf("Second cue"),
                0.5 to emptyList(),
                4.25 to listOf("Second cue"),
            )) {
                p.seekTo(sliderFor(p, at))
                awaitTrue(OPEN_TIMEOUT_MS, "cues at ${ms(at)} are $expected (got ${p.cues})") { p.cues == expected }
                delay(SETTLE_MS)
                check(p.cues == expected) { "cues at ${ms(at)} stay $expected, got ${p.cues}" }
            }
            p.clearTrackSelection(TrackType.TEXT)
            check(p.cues.isEmpty()) { "no cues once the subtitles are off, got ${p.cues}" }
        },
    )

private const val TRACKS_MKV = "tracks-6s.mkv"

private fun VideoPlayerState.audioTracks(): List<MediaTrack> = tracks.filter { it.type == TrackType.AUDIO }

/** Whether [fixture] fails to open with `CodecError` (its codec has no decoder here). */
private suspend fun Conformance.codecMissing(fixture: String): Boolean {
    val p = player()
    p.openUri(host.fixtureUri(fixture), InitialPlayerState.PAUSE)
    awaitTrue(OPEN_TIMEOUT_MS, "$fixture opens or fails") { p.hasMedia || p.error != null }
    val missing = p.error is VideoPlayerError.CodecError
    host.release(p)
    return missing
}

/** [runner] with the fixtures of [remap] swapped for their remuxed copies. */
internal class RemappedHost(
    private val runner: ConformanceHost,
    private val remap: Map<String, String>,
) : ConformanceHost by runner {
    override fun fixtureUri(fixture: String): String = runner.fixtureUri(remap[fixture] ?: fixture)

    override fun httpFixtureUri(fixture: String): String? = runner.httpFixtureUri(remap[fixture] ?: fixture)
}
