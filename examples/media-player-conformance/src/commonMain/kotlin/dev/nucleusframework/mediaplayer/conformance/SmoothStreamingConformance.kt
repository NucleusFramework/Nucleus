package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.VideoPlayerError

/**
 * Microsoft Smooth Streaming (`smooth*.ism/Manifest`, played through `media-smoothstreaming`): the
 * tracks fixture's 320x240 numbered frames and English tone as Smooth Streaming fragments. The
 * contract of a file and of the other streams: exact positions, the frame containing a seek target
 * on screen across fragments, one end, errors.
 */
internal val smoothScenarios: List<PlayerConformance.Scenario> =
    listOf(
        PlayerConformance.Scenario("smooth-open-plays") {
            if (host.playsSmoothStreaming) streamOpenPlays(SMOOTH) else smoothUnsupported()
        },
        PlayerConformance.Scenario("smooth-seek-frame-exact") { ifSmoothSeeks { smoothSeekFrameExact() } },
        PlayerConformance.Scenario("smooth-end-stops-once") { ifSmoothSeeks { streamEndStopsOnce(SMOOTH) } },
        PlayerConformance.Scenario(
            "smooth-manifest-404",
        ) { ifSmooth { streamManifestMissing("missing.ism/Manifest") } },
        PlayerConformance.Scenario("smooth-fragment-404") {
            ifSmooth { streamSegmentMissing(SMOOTH_BROKEN, skipsMissing = false) }
        },
    )

internal const val SMOOTH = "smooth.ism/Manifest"

// smooth.ism whose second video fragment does not exist.
private const val SMOOTH_BROKEN = "smooth-broken.ism/Manifest"

/** Media Foundation and AVFoundation have no Smooth Streaming source. */
internal val ConformanceHost.playsSmoothStreaming: Boolean
    get() = platform != "windows" && platform != "macos" && !platform.startsWith("ios")

private suspend fun Conformance.ifSmooth(block: suspend Conformance.() -> Unit) {
    if (host.playsSmoothStreaming) block() else skip("DEVIATION no Smooth Streaming on ${host.platform}")
}

/**
 * GStreamer (1.28) answers a seek in a Smooth Streaming stream with a gap to the end instead of the
 * fragments: `mssdemux2` seeks to the right fragment and `qtdemux` stamps it right, but the video
 * sink only gets a GAP event from 0, so no frame is shown after any seek. Playback from the start,
 * the end and errors follow the contract on Linux.
 */
internal val ConformanceHost.seeksSmoothStreaming: Boolean get() = platform != "linux"

private suspend fun Conformance.ifSmoothSeeks(block: suspend Conformance.() -> Unit) =
    ifSmooth {
        if (host.seeksSmoothStreaming) {
            block()
        } else {
            skip("DEVIATION GStreamer shows no frame after a seek in a Smooth Streaming stream")
        }
    }

/**
 * A Smooth Streaming manifest has no frame rate, and ExoPlayer shows the first frame at or after a
 * seek target: until playback has shown the frame interval, a paused seek between two frame starts
 * shows the next frame on Android. Every frame start still lands exactly.
 */
internal val ConformanceHost.needsFrameRateForSeeks: Boolean get() = platform.startsWith("android")

private suspend fun Conformance.smoothSeekFrameExact() {
    if (host.needsFrameRateForSeeks) {
        notes += "DEVIATION no frame rate in a Smooth Streaming manifest: a paused seek right after open " +
            "shows the frame at or after its target"
        streamSeekFrameExact(SMOOTH, targets = listOf(3.5, 5.1, 0.7, 2.0, 4.0))
    } else {
        streamSeekFrameExact(SMOOTH)
    }
}

/** Where there is no Smooth Streaming, opening it reports an error at once instead of hanging. */
private suspend fun Conformance.smoothUnsupported() = streamUnsupported(SMOOTH, "Smooth Streaming")

/** Where a [format] has no engine, opening [manifest] reports an error at once instead of hanging. */
internal suspend fun Conformance.streamUnsupported(
    manifest: String,
    format: String,
) {
    notes += "DEVIATION no $format on ${host.platform}"
    val uri = host.httpFixtureUri(manifest) ?: return skip("no HTTP server")
    val p = player()
    p.openUri(uri)
    awaitTrue(ERROR_TIMEOUT_MS, "an unplayable stream reports an error") { p.error != null || p.hasMedia }
    check(!p.hasMedia) { "$format opened on ${host.platform}" }
    check(p.error is VideoPlayerError.SourceError || p.error is VideoPlayerError.CodecError) { "error ${p.error}" }
}
