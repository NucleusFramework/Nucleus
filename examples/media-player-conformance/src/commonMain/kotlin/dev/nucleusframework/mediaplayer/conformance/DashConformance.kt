package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.AdaptiveFormat

/**
 * DASH (`dash*.mpd`, played through `media-dash`): the same segments as the tracks fixture, under
 * an MPD. The contract of a file and of HLS: exact positions, the frame containing a seek target
 * on screen across segments, one end, errors, and the tracks of an adaptive stream.
 */
internal val dashScenarios: List<PlayerConformance.Scenario> =
    listOf(
        PlayerConformance.Scenario("mime-dash") { ifDash { signedManifestPlays(SIGNED_DASH, AdaptiveFormat.DASH) } },
        PlayerConformance.Scenario("dash-open-plays") {
            if (host.playsDash) streamOpenPlays(DASH) else streamUnsupported(DASH, "DASH")
        },
        PlayerConformance.Scenario("dash-seek-frame-exact") { ifDash { streamSeekFrameExact(DASH) } },
        PlayerConformance.Scenario("dash-end-stops-once") { ifDash { streamEndStopsOnce(DASH) } },
        PlayerConformance.Scenario("dash-manifest-404") { ifDash { streamManifestMissing("missing.mpd") } },
        PlayerConformance.Scenario("dash-segment-404") {
            ifDash { streamSegmentMissing(DASH_BROKEN, host.skipsMissingSegments) }
        },
        PlayerConformance.Scenario("dash-tracks-list") { ifDash { tracksList(DASH_TRACKS) } },
        PlayerConformance.Scenario("dash-tracks-video-variant") { ifDash { tracksVideoVariant(DASH_TRACKS) } },
        PlayerConformance.Scenario("dash-tracks-audio-language") { ifDash { tracksAudioLanguage(DASH_TRACKS) } },
        PlayerConformance.Scenario("dash-tracks-subtitles") { ifDash { tracksSubtitles(DASH_TRACKS) } },
    )

/** AVFoundation has no DASH source (Apple streams HLS only). */
internal val ConformanceHost.playsDash: Boolean get() = platform != "macos" && !platform.startsWith("ios")

private suspend fun Conformance.ifDash(block: suspend Conformance.() -> Unit) {
    if (host.playsDash) block() else skip("DEVIATION no DASH on ${host.platform}")
}

// The 320x240 numbered frames and the English tone.
private const val DASH = "dash.mpd"

// Both variants, both languages and the English WebVTT subtitles.
private const val DASH_TRACKS = "dash-tracks.mpd"

// dash.mpd whose second video segment does not exist.
private const val DASH_BROKEN = "dash-broken.mpd"
