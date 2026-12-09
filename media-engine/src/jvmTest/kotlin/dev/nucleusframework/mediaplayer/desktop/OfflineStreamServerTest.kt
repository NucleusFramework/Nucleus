package dev.nucleusframework.mediaplayer.desktop

import com.sun.net.httpserver.HttpServer
import dev.nucleusframework.mediaplayer.DownloadState
import dev.nucleusframework.mediaplayer.MediaDownloads
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A DASH and a Smooth Streaming stream downloaded from the conformance fixtures, then served by
 * [OfflineServer] with the origin gone: the manifest from its stored name, every segment from the
 * URL a player resolves from it, byte for byte.
 */
class OfflineStreamServerTest {
    private val fixtures = File("../media-player/fixtures").absoluteFile
    private lateinit var origin: HttpServer
    private val client = HttpClient.newHttpClient()

    @BeforeTest
    fun start() {
        System.setProperty("nucleus.media.downloadsDir", Files.createTempDirectory("nucleus-offline").toString())
        origin =
            HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
                createContext("/fixtures/") { exchange ->
                    exchange.use {
                        val file = File(fixtures, it.requestURI.path.removePrefix("/fixtures/"))
                        if (file.isFile) {
                            it.sendResponseHeaders(200, file.length())
                            file.inputStream().use { input -> input.copyTo(it.responseBody) }
                        } else {
                            it.sendResponseHeaders(404, -1)
                        }
                    }
                }
                start()
            }
    }

    @AfterTest
    fun stop() = origin.stop(0)

    @Test
    fun servesAStoredDashStream() {
        val stored = storeAndGoOffline("dash.mpd")
        assertTrue(stored.endsWith("/fixtures/dash.mpd"), stored)
        assertEquals(File(fixtures, "dash.mpd").readText(), String(get(stored)))
        for (name in listOf("trk-v240-init.mp4", "trk-v240-2.m4s", "trk-a-en-0.m4s")) {
            assertContentEquals(File(fixtures, name).readBytes(), get(URI(stored).resolve(name).toString()), name)
        }
    }

    @Test
    fun servesAStoredSmoothStream() {
        val stored = storeAndGoOffline("smooth.ism/Manifest")
        for (name in listOf(
            "QualityLevels(600000)/Fragments(video=60000)",
            "QualityLevels(128000)/Fragments(audio=192000)",
        )) {
            assertContentEquals(
                File(fixtures, "smooth.ism/$name").readBytes(),
                get(URI(stored).resolve(name).toString()),
                name,
            )
        }
    }

    private fun storeAndGoOffline(fixture: String): String {
        val uri = "http://127.0.0.1:${origin.address.port}/fixtures/$fixture"
        MediaDownloads.download(uri)
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (MediaDownloads.downloads.value.none { it.uri == uri && it.state == DownloadState.COMPLETED }) {
            val failed =
                MediaDownloads.downloads.value.firstOrNull {
                    it.uri == uri && it.state == DownloadState.FAILED
                }
            check(failed == null) { "download failed: ${failed?.error}" }
            check(System.currentTimeMillis() < deadline) { "download timed out" }
            Thread.sleep(POLL_MS)
        }
        origin.stop(0)
        return assertNotNull(MediaDownloads.storedUri(uri))
    }

    private fun get(url: String): ByteArray {
        val response = client.send(HttpRequest.newBuilder(URI(url)).build(), HttpResponse.BodyHandlers.ofByteArray())
        assertEquals(200, response.statusCode(), url)
        return response.body()
    }

    private companion object {
        const val TIMEOUT_MS = 20_000L
        const val POLL_MS = 50L
    }
}
