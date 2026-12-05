package dev.nucleusframework.mediaplayer.linux

import dev.nucleusframework.mediaplayer.AdaptiveFormat
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

class AdaptiveVariantsTest {
    @Test
    fun discoversVariantsFromTheHintEvenWithAMisleadingExtension() {
        val directory = Files.createTempDirectory("variant-manifests").toFile()
        try {
            val hls = directory.resolve("manifest")
            hls.writeText(
                """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=50000,RESOLUTION=160x90
                low.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=120000,RESOLUTION=320x180
                high.m3u8
                """.trimIndent(),
            )
            val dash = directory.resolve("video.m3u8")
            dash.writeText(
                """
                <MPD><Period><AdaptationSet>
                <Representation width="160" height="90" bandwidth="50000"/>
                <Representation width="320" height="180" bandwidth="120000"/>
                </AdaptationSet></Period></MPD>
                """.trimIndent(),
            )
            for ((file, format) in listOf(hls to AdaptiveFormat.HLS, dash to AdaptiveFormat.DASH)) {
                val manifest = CompletableFuture<AdaptiveVariants.Manifest>()
                AdaptiveVariants.read(file.toURI().toString(), format, video = true) { manifest.complete(it) }
                assertEquals(listOf(160, 320), manifest.get(5, TimeUnit.SECONDS).variants.map { it.width })
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
