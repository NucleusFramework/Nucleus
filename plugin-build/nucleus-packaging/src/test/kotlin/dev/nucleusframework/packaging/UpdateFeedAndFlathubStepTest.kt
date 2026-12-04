package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.FlathubArch
import dev.nucleusframework.desktop.application.internal.FlathubChecks
import dev.nucleusframework.desktop.application.internal.FlathubRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.util.zip.GZIPOutputStream

class UpdateFeedAndFlathubStepTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `mergeUpdateYml merges multiple per-format manifests into outputDir`() {
        val debDir = tempFolder.newFolder("deb")
        debDir.resolve("latest-linux.yml").writeText(
            """
            version: 2.0.0
            files:
              - url: demo-2.0.0-x64.deb
                sha512: HASH_DEB
                size: 1000
            path: demo-2.0.0-x64.deb
            sha512: HASH_DEB
            releaseDate: '2026-01-01T10:00:00.000Z'
            """.trimIndent(),
        )
        val appImgDir = tempFolder.newFolder("appimage")
        appImgDir.resolve("latest-linux.yml").writeText(
            """
            version: 2.0.0
            files:
              - url: demo-2.0.0-x64.AppImage
                sha512: HASH_APPIMAGE
                size: 2000
            path: demo-2.0.0-x64.AppImage
            sha512: HASH_APPIMAGE
            releaseDate: '2026-01-01T12:00:00.000Z'
            """.trimIndent(),
        )
        val outDir = tempFolder.newFolder("merged")

        val result =
            NucleusPackaging.mergeUpdateYml(
                config = PackagingConfig(),
                request = MergeUpdateYmlRequest(inputDirs = listOf(debDir, appImgDir), outputDir = outDir),
            )
        assertFalse(result.uploadedToS3)
        assertEquals(1, result.writtenFiles.size)
        val content = result.writtenFiles.single().readText()
        assertTrue(content.contains("demo-2.0.0-x64.deb"))
        assertTrue(content.contains("demo-2.0.0-x64.AppImage"))
    }

    @Test
    fun `generateFlathubRepository writes manifest and flathub json from local tar gz`() {
        val config =
            PackagingConfig(
                nativeDistributions =
                    DistributionsConfig(
                        packageName = "demo",
                        appName = "Demo",
                        packageVersion = "1.0.0",
                        vendor = "Demo Org",
                        description = "A demo desktop app.",
                        linux =
                            LinuxConfig(
                                flathub =
                                    FlathubConfig(
                                        enabled = true,
                                        appId = "org.example.Demo",
                                        summary = "Compact desktop demo",
                                        projectLicense = "MIT",
                                        categories = listOf("Utility"),
                                        arches = listOf(FlathubArch.X86_64),
                                        screenshots = listOf(FlathubScreenshotConfig("https://example.org/shot.png", "Main")),
                                    ),
                            ),
                    ),
            )
        val spec = FlathubSpecResolver.resolveSpec(config.nativeDistributions, "demo")
        assertNotNull(spec)
        assertTrue(FlathubChecks.problems(spec!!).isEmpty())

        val tarGz = tempFolder.newFile("demo-1.0.0.tar.gz")
        val iconBytes = FlathubSpecResolver.resolveLinuxIconBytes(config.nativeDistributions, null)
        val archiveFiles = FlathubRepository.archiveFiles(spec, iconBytes)
        writeMinimalTarGz(tarGz, archiveFiles)

        val repoDir = tempFolder.newFolder("flathub-repo")
        NucleusPackaging.generateFlathubRepository(
            config = config,
            request =
                FlathubRepositoryRequest(
                    outputDir = repoDir,
                    fallbackExecutableName = "demo",
                    localArchive = tarGz,
                    targetArch = TargetArch.X64,
                ),
        )
        val manifest = repoDir.resolve("org.example.Demo.yml")
        val flathubJson = repoDir.resolve("flathub.json")
        assertTrue(manifest.isFile)
        assertTrue(manifest.readText().contains("id: org.example.Demo"))
        assertTrue(flathubJson.isFile)
        assertTrue(flathubJson.readText().contains("x86_64"))
    }

    private fun writeMinimalTarGz(
        dest: java.io.File,
        entries: Map<String, ByteArray>,
    ) {
        val tarBytes = ByteArrayOutputStream()
        for ((name, data) in entries) {
            val header = ByteArray(512)
            val nameBytes = "demo-1.0.0/$name".toByteArray(Charsets.UTF_8)
            System.arraycopy(nameBytes, 0, header, 0, nameBytes.size)
            writeOctal(header, 100, 8, 0b110100100) // 0644
            writeOctal(header, 108, 8, 0)
            writeOctal(header, 116, 8, 0)
            writeOctal(header, 124, 12, data.size.toLong())
            writeOctal(header, 136, 12, 0)
            for (i in 148 until 156) header[i] = ' '.code.toByte()
            header[156] = '0'.code.toByte()
            val checksum = header.sumOf { it.toInt() and 0xFF }.toLong()
            writeOctal(header, 148, 8, checksum)
            tarBytes.write(header)
            tarBytes.write(data)
            val rem = data.size % 512
            if (rem != 0) tarBytes.write(ByteArray(512 - rem))
        }
        tarBytes.write(ByteArray(1024))
        GZIPOutputStream(FileOutputStream(dest)).use { it.write(tarBytes.toByteArray()) }
    }

    private fun writeOctal(
        buf: ByteArray,
        offset: Int,
        length: Int,
        value: Long,
    ) {
        val str = value.toString(8).padStart(length - 1, '0')
        for (i in 0 until length - 1) {
            buf[offset + i] = str[i].code.toByte()
        }
        buf[offset + length - 1] = 0
    }
}
