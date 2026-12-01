package dev.nucleusframework.mediaplayer.offline

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OfflineDownloaderTest {
    @Test
    fun resolvesLikeABrowser() {
        val base = "https://cdn.example/a/b/master.m3u8?token=1"
        assertEquals("https://cdn.example/a/b/v1/index.m3u8", resolveUrl(base, "v1/index.m3u8"))
        assertEquals("https://cdn.example/a/seg.ts", resolveUrl(base, "../seg.ts"))
        assertEquals("https://cdn.example/root.ts", resolveUrl(base, "/root.ts"))
        assertEquals("https://other.example/x.ts", resolveUrl(base, "//other.example/x.ts"))
        assertEquals("http://abs.example/y.ts", resolveUrl(base, "http://abs.example/y.ts"))
        // A page-relative base (the web runner's fixtures) has no origin.
        assertEquals("/fixtures/hls-0.m4s", resolveUrl("/fixtures/hls.m3u8", "hls-0.m4s"))
    }

    @Test
    fun readsAndRewritesPlaylists() {
        val master =
            """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="en",URI="audio/en.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=1
            video/720
            #EXT-X-I-FRAME-STREAM-INF:URI="iframes.m3u8"
            """.trimIndent()
        assertEquals(
            listOf(
                HlsPlaylists.Reference("audio/en.m3u8", true),
                HlsPlaylists.Reference("video/720", true),
                HlsPlaylists.Reference("iframes.m3u8", true),
            ),
            HlsPlaylists.references(master),
        )
        val media =
            """
            #EXTM3U
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-KEY:METHOD=SAMPLE-AES,URI="skd://key"
            #EXTINF:2.0,
            seg0.m4s
            """.trimIndent()
        assertEquals(
            listOf(HlsPlaylists.Reference("init.mp4", false), HlsPlaylists.Reference("seg0.m4s", false)),
            HlsPlaylists.references(media),
        )
        val rewritten = HlsPlaylists.rewrite(media) { "local-$it" }
        assertTrue("URI=\"local-init.mp4\"" in rewritten && "\nlocal-seg0.m4s" in rewritten, rewritten)
    }

    @Test
    fun storesAStreamUnderLocalNames() =
        runTest {
            val remote =
                mapOf(
                    "https://h/m.m3u8" to "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv/p.m3u8\n",
                    "https://h/v/p.m3u8" to
                        "#EXTM3U\n#EXT-X-MAP:URI=\"i.mp4\"\n#EXTINF:2,\ns0.m4s\n#EXTINF:2,\ns1.m4s\n",
                )
            val saved = mutableMapOf<String, String>()
            val store =
                object : OfflineStore {
                    override suspend fun fetchText(
                        url: String,
                        headers: Map<String, String>,
                    ) = remote.getValue(url)

                    override suspend fun save(
                        url: String,
                        headers: Map<String, String>,
                        name: String,
                        onBytes: (Long) -> Unit,
                    ): Long {
                        saved[name] = url
                        return 10
                    }

                    override suspend fun saveText(
                        name: String,
                        text: String,
                    ) {
                        saved[name] = text
                    }
                }
            var progress = 0L
            assertEquals(ENTRY_PLAYLIST, downloadMedia("https://h/m.m3u8", emptyMap(), store) { progress = it })
            assertEquals("https://h/v/i.mp4", saved["r2.mp4"])
            assertEquals("https://h/v/s1.m4s", saved["r4.m4s"])
            assertTrue("\np1.m3u8" in saved.getValue(ENTRY_PLAYLIST), saved.getValue(ENTRY_PLAYLIST))
            assertTrue("URI=\"r2.mp4\"" in saved.getValue("p1.m3u8") && "\nr3.m4s" in saved.getValue("p1.m3u8"))
            assertEquals(30, progress)
            assertFailsWith<IllegalArgumentException> { downloadMedia("https://h/x.mpd", emptyMap(), store) {} }
        }
}
