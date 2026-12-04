package dev.nucleusframework.desktop.application.internal.electronbuilder

import dev.nucleusframework.packaging.NoopNucleusLogger
import dev.nucleusframework.desktop.application.dsl.ReleaseChannel
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.internal.utils.OS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage

class CoreElectronBuilderPackagingTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `resolves names appIds packageJson icon set and missing update yml`() {
        assertEquals(
            "MyApp",
            CoreElectronBuilderPackaging.resolveProductName(
                targetOS = OS.MacOS,
                macBundleName = "MyApp",
                executableName = "myapp",
                appName = "App",
                packageName = "pkg",
            ),
        )
        assertEquals(
            "com.example.mac",
            CoreElectronBuilderPackaging.resolveAppId(OS.MacOS, macBundleId = "com.example.mac", fallbackPackageName = "pkg"),
        )
        assertEquals(
            "com.app.pkg",
            CoreElectronBuilderPackaging.resolveAppId(OS.Windows, fallbackPackageName = "pkg"),
        )
        assertEquals("my-app-1", CoreElectronBuilderPackaging.toNpmPackageName("My App 1!"))

        val outDir = tempFolder.newFolder("eb-pkg")
        val pkgJson =
            CoreElectronBuilderPackaging.writePackageJson(
                outDir,
                CoreElectronBuilderPackaging.PackageJsonMetadata(
                    rawName = "Demo App",
                    version = "1.0.0",
                    description = "Desc",
                    vendor = "Acme",
                    githubOwner = "acme",
                    githubRepo = "demo",
                ),
            )
        val pkgText = pkgJson.readText()
        assertTrue(pkgText.contains("\"name\": \"demo-app\""))
        assertTrue(pkgText.contains("https://github.com/acme/demo.git"))

        val iconsDir =
            CoreElectronBuilderPackaging.writeLinuxIconSet(
                BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB),
                outDir,
            )
        assertTrue(iconsDir.resolve("16x16.png").isFile)
        assertTrue(iconsDir.resolve("512x512.png").isFile)

        outDir.resolve("demo-1.0.0-x64.AppImage").writeBytes("binary".toByteArray())
        CoreElectronBuilderPackaging.generateMissingUpdateYml(
            outputDir = outDir,
            targetFormat = TargetFormat.AppImage,
            channel = ReleaseChannel.Latest,
            version = "1.0.0",
            logger = NoopNucleusLogger,
        )
        val yml = outDir.resolve("latest-linux.yml")
        assertNotNull(yml.takeIf { it.isFile })
        assertTrue(yml.readText().contains("demo-1.0.0-x64.AppImage"))
    }
}
