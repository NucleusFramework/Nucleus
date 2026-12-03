package dev.nucleusframework.cli

import dev.nucleusframework.desktop.application.internal.UpdateFeedServer
import dev.nucleusframework.desktop.application.internal.UpdateYmlChecksums
import dev.nucleusframework.desktop.application.internal.UpdateYmlMerger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PackagingEnginesTest {
    @Test
    fun updateFeedEngineMergesManifestsUpdatesChecksumsAndParsesRanges() {
        val debYml =
            """
            version: 2.0.0
            files:
              - url: demo-2.0.0-x64.deb
                sha512: HASH_DEB
                size: 1000
            path: demo-2.0.0-x64.deb
            sha512: HASH_DEB
            releaseDate: '2026-01-01T10:00:00.000Z'
            """.trimIndent()
        val appImageYml =
            """
            version: 2.0.0
            files:
              - url: demo-2.0.0-x64.AppImage
                sha512: HASH_APPIMAGE
                size: 2000
            path: demo-2.0.0-x64.AppImage
            sha512: HASH_APPIMAGE
            releaseDate: '2026-01-01T12:00:00.000Z'
            """.trimIndent()

        val merged = UpdateYmlMerger.merge(listOf(debYml, appImageYml))
        assertTrue(merged.contains("demo-2.0.0-x64.AppImage"))
        assertTrue(merged.contains("demo-2.0.0-x64.deb"))
        assertTrue(merged.contains("2026-01-01T12:00:00.000Z"))

        val updated = UpdateYmlChecksums.updateYamlEntry(merged, "demo-2.0.0-x64.deb", "NEW_HASH", 1234)
        assertTrue(updated.contains("sha512: NEW_HASH"))
        assertTrue(updated.contains("size: 1234"))

        assertEquals(0L to 15L, UpdateFeedServer.parseRange("bytes=0-15", 100))
        assertEquals(90L to 99L, UpdateFeedServer.parseRange("bytes=-10", 100))
    }
}
