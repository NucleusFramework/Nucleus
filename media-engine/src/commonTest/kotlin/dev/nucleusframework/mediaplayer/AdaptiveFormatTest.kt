package dev.nucleusframework.mediaplayer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AdaptiveFormatTest {
    @Test
    fun recognizesManifestTypesWithoutParameters() {
        for (type in listOf(
            "application/vnd.apple.mpegurl",
            "application/x-mpegURL",
            "audio/mpegurl",
            "audio/x-mpegurl",
        )) {
            assertEquals(AdaptiveFormat.HLS, AdaptiveFormat.fromMimeType(type), type)
        }
        assertEquals(AdaptiveFormat.DASH, AdaptiveFormat.fromMimeType(" Application/DASH+XML ; charset=utf-8"))
        for (type in listOf(null, "", "video/mp4", "application/dash+xml-other")) {
            assertNull(AdaptiveFormat.fromMimeType(type))
        }
    }
}
