package dev.nucleusframework.cli

import dev.nucleusframework.cli.config.ConfigLoader
import dev.nucleusframework.cli.pipeline.FlathubEngine
import dev.nucleusframework.desktop.application.internal.FlathubChecks
import dev.nucleusframework.desktop.application.internal.FlathubRepository
import dev.nucleusframework.desktop.application.internal.FlathubSource
import dev.nucleusframework.desktop.application.internal.UpdateFeedServer
import dev.nucleusframework.desktop.application.internal.UpdateYmlChecksums
import dev.nucleusframework.desktop.application.internal.UpdateYmlMerger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PackagingEnginesTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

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

    @Test
    fun flathubEngineValidatesSpecAndGeneratesMetadata() {
        val cfg =
            ConfigLoader.parseString(
                """
                [application.nativeDistributions]
                packageName = "demo"
                appName = "Demo"
                packageVersion = "1.0.0"
                vendor = "Demo Org"
                description = "A demo desktop app."
                [application.nativeDistributions.linux.flathub]
                enabled = true
                appId = "org.example.Demo"
                summary = "Compact desktop demo"
                projectLicense = "MIT"
                arches = ["x86_64"]
                [[application.nativeDistributions.linux.flathub.screenshots]]
                url = "https://example.org/shot.png"
                caption = "Main window"
                """.trimIndent(),
                "toml",
            )
        val spec = FlathubEngine.resolveSpec(cfg.application.nativeDistributions, "demo")
        assertNotNull(spec)
        assertTrue(FlathubChecks.problems(spec!!).isEmpty())

        val metainfo = FlathubRepository.metainfo(spec)
        assertTrue(metainfo.contains("<id>org.example.Demo</id>"))
        assertTrue(metainfo.contains("<project_license>MIT</project_license>"))

        val manifest =
            FlathubRepository.manifest(
                spec,
                listOf(FlathubSource(spec.arches.first(), "demo-1.0.0.tar.gz", isUrl = false, sha256 = "deadbeef")),
            )
        assertTrue(manifest.contains("id: org.example.Demo"))
        assertTrue(manifest.contains("sha256: deadbeef"))

        val flathubJson = FlathubRepository.flathubJson(spec)
        assertNotNull(flathubJson)
        assertTrue(flathubJson!!.contains("x86_64"))
    }
}
