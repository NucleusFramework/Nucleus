package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.MediaItem

/**
 * Request headers: `/auth/<fixture>` answers only with [AUTH_HEADER] (403 otherwise), for the
 * media and, for HLS, its playlists and segments.
 */
internal val headerScenarios: List<PlayerConformance.Scenario> =
    listOf(
        PlayerConformance.Scenario("headers-refused-without") { headersRefusedWithout() },
        PlayerConformance.Scenario("headers-file") { headersFile() },
        PlayerConformance.Scenario("headers-hls") { headersHls() },
    )

private val TOKEN = mapOf(AUTH_HEADER to AUTH_TOKEN)

private fun Conformance.authUri(fixture: String): String? =
    if (!host.checksHeaders) {
        null.also { skip("no server checking headers") }
    } else {
        host.httpFixtureUri(
            AUTH_PREFIX + fixture,
        )
    }

private suspend fun Conformance.headersRefusedWithout() {
    val uri = authUri("colors-6s.mp4") ?: return
    val p = player()
    p.openUri(uri)
    awaitTrue(ERROR_TIMEOUT_MS, "a refused source reports an error") { p.error != null || p.hasMedia }
    check(!p.hasMedia) { "without the header the server refuses: it played" }
    expectTrace(p, "loading", "error:SourceError")
}

private suspend fun Conformance.headersFile() {
    val uri = authUri("colors-6s.mp4") ?: return
    val p = player()
    p.setPlaylist(listOf(MediaItem(uri, headers = TOKEN)), initializeplayerState = InitialPlayerState.PAUSE)
    awaitTrue(OPEN_TIMEOUT_MS, "opens with the header (error=${p.error})") { p.hasMedia || p.error != null }
    check(p.error == null) { "failed with the header: ${p.error}" }
    expectFrame(p, 0, "first frame")
    p.seekTo(sliderFor(p, 4.5))
    expectFrame(p, frameAt(4.5), "a seek, a range request with the header")
    expectTrace(p, "loading", "paused")
}

private suspend fun Conformance.headersHls() {
    val uri = authUri("hls.m3u8") ?: return
    val p = player()
    p.setPlaylist(listOf(MediaItem(uri, headers = TOKEN)))
    awaitTrue(OPEN_TIMEOUT_MS, "opens with the header (error=${p.error})") { p.hasMedia || p.error != null }
    check(p.error == null) { "failed with the header: ${p.error}" }
    awaitTrue(END_TIMEOUT_MS, "plays into the second segment, every request with the header") { p.currentTime > 2.5 }
    check(p.error == null) { "a segment was refused: ${p.error}" }
    expectTrace(p, "loading", "playing")
}
