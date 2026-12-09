package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.DownloadState
import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.MediaDownload
import dev.nucleusframework.mediaplayer.MediaDownloads

/**
 * Offline playback ([MediaDownloads]): a file, an HLS, a DASH and a Smooth Streaming stream are
 * downloaded over HTTP, then the server stops answering (503) and the same URI still plays from
 * the device, to the frame; removed, it no longer opens. Where the platform plays no DASH or Smooth
 * Streaming at all (AVFoundation), there is nothing to store.
 */
internal val offlineScenarios: List<PlayerConformance.Scenario> =
    listOf(
        PlayerConformance.Scenario("offline-file") { offline("colors-6s.mp4", stream = false) },
        PlayerConformance.Scenario("offline-hls") { offline("hls.m3u8", stream = true) },
        PlayerConformance.Scenario("offline-dash") {
            when {
                host.platform.startsWith("ios") -> streamNotStored("dash.mpd", "DASH")
                host.playsDash -> offline("dash.mpd", stream = true)
                else -> skip("DEVIATION no DASH on ${host.platform}")
            }
        },
        PlayerConformance.Scenario("offline-smooth") {
            when {
                host.platform.startsWith("ios") -> streamNotStored(SMOOTH, "Smooth Streaming")
                !host.playsSmoothStreaming -> skip("DEVIATION no Smooth Streaming on ${host.platform}")
                !host.seeksSmoothStreaming -> {
                    notes += "DEVIATION GStreamer shows no frame after a seek in a Smooth Streaming stream: " +
                        "the stored copy is checked without seeks"
                    offline(SMOOTH, stream = true, seeks = emptyList())
                }
                // No frame rate in the manifest: ExoPlayer shows the frame at or after a paused seek
                // target until it has played, so the targets are frame starts there.
                host.needsFrameRateForSeeks -> offline(SMOOTH, stream = true, seeks = listOf(2.5, 0.7, 4.0))
                else -> offline(SMOOTH, stream = true)
            }
        },
    )

/** AVFoundation plays neither DASH nor Smooth Streaming: the download fails clearly, it never claims a copy. */
private suspend fun Conformance.streamNotStored(
    manifest: String,
    format: String,
) {
    notes += "DEVIATION no $format downloads on ${host.platform} (no $format playback)"
    val uri = host.httpFixtureUri(manifest) ?: return skip("no HTTP server")
    MediaDownloads.remove(uri)
    MediaDownloads.download(uri)
    awaitTrue(DOWNLOAD_TIMEOUT_MS, "the download ends (${downloadOf(uri)})") {
        downloadOf(uri)?.state.let { it == DownloadState.COMPLETED || it == DownloadState.FAILED }
    }
    check(downloadOf(uri)?.state == DownloadState.FAILED) { "a $format download fails clearly: ${downloadOf(uri)}" }
    MediaDownloads.remove(uri)
}

private const val DOWNLOAD_TIMEOUT_MS = 20_000L
private const val FIXTURE_BYTES_MIN = 10_000L

private fun downloadOf(uri: String): MediaDownload? = MediaDownloads.downloads.value.firstOrNull { it.uri == uri }

private suspend fun Conformance.offline(
    fixture: String,
    stream: Boolean,
    seeks: List<Double> = listOf(2.5, 4.533, 0.7),
) {
    val uri = host.httpFixtureUri(fixture) ?: return skip("no HTTP server")
    MediaDownloads.remove(uri)
    awaitTrue(DOWNLOAD_TIMEOUT_MS, "an earlier copy is removed") { downloadOf(uri) == null }
    MediaDownloads.download(uri)
    val ms =
        awaitTrue(DOWNLOAD_TIMEOUT_MS, "the download completes (${downloadOf(uri)})") {
            downloadOf(uri)?.state.let { it == DownloadState.COMPLETED || it == DownloadState.FAILED }
        }
    val stored = downloadOf(uri)!!
    metrics += "download=${ms}ms bytes=${stored.bytesDownloaded}"
    check(stored.state == DownloadState.COMPLETED) { "download failed: ${stored.error}" }
    check(stored.bytesDownloaded > FIXTURE_BYTES_MIN && stored.totalBytes == stored.bytesDownloaded) {
        "every byte stored and counted: $stored"
    }
    if (!host.setServerOffline(true)) return skip("the runner cannot take its server offline")
    try {
        val p = player()
        p.openUri(uri, InitialPlayerState.PAUSE)
        awaitTrue(OPEN_TIMEOUT_MS, "the stored copy opens offline (error=${p.error})") { p.hasMedia || p.error != null }
        check(p.error == null) { "the stored copy plays offline: ${p.error}" }
        expectFrame(p, 0, "first frame, offline")
        for (target in seeks) {
            p.seekTo(sliderFor(p, target))
            expectFrame(p, frameAt(target), "frame of ${ms(target)}, offline")
            check(exactly(p.currentTime, target)) { "offline seek to ${ms(target)} lands at ${ms(p.currentTime)}" }
        }
        p.play()
        expectAdvancing(p, "playback offline")
        host.release(p)
        MediaDownloads.remove(uri)
        awaitTrue(DOWNLOAD_TIMEOUT_MS, "the copy is removed") { downloadOf(uri) == null }
        val q = player()
        q.openUri(uri)
        awaitTrue(ERROR_TIMEOUT_MS, "removed, it does not open offline") { q.error != null || q.hasMedia }
        check(!q.hasMedia) { "removed, ${if (stream) "the stream" else "the file"} still opened offline" }
    } finally {
        host.setServerOffline(false)
    }
}
