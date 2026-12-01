package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.DownloadState
import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.MediaDownload
import dev.nucleusframework.mediaplayer.MediaDownloads

/**
 * Offline playback ([MediaDownloads]): a file and an HLS stream are downloaded over HTTP, then
 * the server stops answering (503) and the same URI still plays from the device, to the frame;
 * removed, it no longer opens.
 */
internal val offlineScenarios: List<PlayerConformance.Scenario> =
    listOf(
        PlayerConformance.Scenario("offline-file") { offline("colors-6s.mp4", stream = false) },
        PlayerConformance.Scenario("offline-hls") { offline("hls.m3u8", stream = true) },
        PlayerConformance.Scenario("offline-dash") {
            if (host.platform.startsWith("android")) offline("dash.mpd", stream = true) else dashNotStored()
        },
    )

/** Our downloader (desktop, web) does not crawl DASH segments: the download fails, it never claims a copy. */
private suspend fun Conformance.dashNotStored() {
    notes += "DEVIATION no DASH downloads on ${host.platform} (Media3 only)"
    val uri = host.httpFixtureUri("dash.mpd") ?: return skip("no HTTP server")
    MediaDownloads.remove(uri)
    MediaDownloads.download(uri)
    awaitTrue(DOWNLOAD_TIMEOUT_MS, "the download ends (${downloadOf(uri)})") {
        downloadOf(uri)?.state.let { it == DownloadState.COMPLETED || it == DownloadState.FAILED }
    }
    check(downloadOf(uri)?.state == DownloadState.FAILED) { "a DASH download fails clearly: ${downloadOf(uri)}" }
    MediaDownloads.remove(uri)
}

private const val DOWNLOAD_TIMEOUT_MS = 20_000L
private const val FIXTURE_BYTES_MIN = 10_000L

private fun downloadOf(uri: String): MediaDownload? = MediaDownloads.downloads.value.firstOrNull { it.uri == uri }

private suspend fun Conformance.offline(
    fixture: String,
    stream: Boolean,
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
        for (target in listOf(2.5, 4.533, 0.7)) {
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
