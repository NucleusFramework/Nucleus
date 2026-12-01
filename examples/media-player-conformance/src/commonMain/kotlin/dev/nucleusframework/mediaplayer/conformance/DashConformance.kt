package dev.nucleusframework.mediaplayer.conformance

/**
 * DASH (`dash*.mpd`, played through `media-dash`): the same segments as the tracks fixture, under
 * an MPD. The contract of a file and of HLS: exact positions, the frame containing a seek target
 * on screen across segments, one end, errors, and the tracks of an adaptive stream.
 */
internal val dashScenarios: List<PlayerConformance.Scenario> =
    listOf(
        PlayerConformance.Scenario("dash-open-plays") { streamOpenPlays(DASH) },
        PlayerConformance.Scenario("dash-seek-frame-exact") { streamSeekFrameExact(DASH) },
        PlayerConformance.Scenario("dash-end-stops-once") { streamEndStopsOnce(DASH) },
        PlayerConformance.Scenario("dash-manifest-404") { streamManifestMissing("missing.mpd") },
        PlayerConformance.Scenario("dash-segment-404") { streamSegmentMissing(DASH_BROKEN, host.skipsMissingSegments) },
        PlayerConformance.Scenario("dash-tracks-list") { tracksList(DASH_TRACKS) },
        PlayerConformance.Scenario("dash-tracks-video-variant") { tracksVideoVariant(DASH_TRACKS) },
        PlayerConformance.Scenario("dash-tracks-audio-language") { tracksAudioLanguage(DASH_TRACKS) },
        PlayerConformance.Scenario("dash-tracks-subtitles") { tracksSubtitles(DASH_TRACKS) },
    )

// The 320x240 numbered frames and the English tone.
private const val DASH = "dash.mpd"

// Both variants, both languages and the English WebVTT subtitles.
private const val DASH_TRACKS = "dash-tracks.mpd"

// dash.mpd whose second video segment does not exist.
private const val DASH_BROKEN = "dash-broken.mpd"
