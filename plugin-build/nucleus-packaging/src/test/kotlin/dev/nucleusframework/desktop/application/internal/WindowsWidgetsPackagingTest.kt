package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.electronbuilder.CoreElectronBuilderConfigGenerator
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbAppXSpec
import dev.nucleusframework.desktop.application.internal.electronbuilder.EbWindowsSpec
import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.packaging.AppXConfig
import dev.nucleusframework.packaging.DistributionsConfig
import dev.nucleusframework.packaging.WindowsConfig
import dev.nucleusframework.packaging.WindowsWidgetDefinitionConfig
import dev.nucleusframework.packaging.WindowsWidgetsConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

class WindowsWidgetsPackagingTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun png(
        name: String,
        width: Int,
        height: Int,
    ): File = temp.newFile(name).also { ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB), "png", it) }

    @Test
    fun `widgets stage images, template and extensions`() {
        val distConfig =
            DistributionsConfig(
                windows =
                    WindowsConfig(
                        appx = AppXConfig(identityName = "Acme.Demo"),
                        widgets =
                            WindowsWidgetsConfig(
                                enabled = true,
                                definitions =
                                    listOf(
                                        WindowsWidgetDefinitionConfig(
                                            id = "Counter",
                                            displayName = "Counter & co",
                                            sizes = listOf("small", "medium"),
                                            iconPath = png("icon.png", 64, 64).absolutePath,
                                            screenshotPath = png("preview.png", 300, 304).absolutePath,
                                            previewDarkPath = png("dark.png", 300, 304).absolutePath,
                                            webRequestFilter = "https://example.com/api/*",
                                        ),
                                    ),
                            ),
                    ),
            )
        val appImage = temp.newFolder("app")
        val staged =
            WindowsWidgetsPackaging.stage(
                widgets = distConfig.windows.widgets,
                identity = WindowsWidgetsPackaging.identity(distConfig),
                displayName = "Acme Demo",
                executableName = "Demo",
                appImageDir = appImage,
                workDir = temp.newFolder("work"),
                extraExtensions = "",
                warn = { error("unexpected warning: $it") },
            )

        assertTrue(appImage.resolve("widgets/Counter/icon.png").isFile)
        assertTrue(appImage.resolve("widgets/Counter/preview.png").isFile)
        assertTrue(appImage.resolve("widgets/Counter/preview-dark.png").isFile)
        assertTrue(staged.manifestTemplate.readText().contains("Microsoft.WindowsAppRuntime.1.8"))

        val clsid = WindowsWidgetsPackaging.clsid("Acme.Demo").toString().uppercase()
        val xml = staged.extensions.readText()
        for (expected in listOf(
            "<com:ExeServer Executable=\"app\\Demo.exe\" Arguments=\"-RegisterProcessAsComServer\"",
            "<com:Class Id=\"$clsid\"",
            "<CreateInstance ClassId=\"$clsid\" />",
            "PublicFolder=\"assets\"",
            "DisplayName=\"Acme Demo\" Id=\"NucleusWidgets\"",
            "<Definition Id=\"Counter\" DisplayName=\"Counter &amp; co\"",
            "WebRequestFilter=\"https://example.com/api/*\"",
            "<Size Name=\"small\" />",
            "<Size Name=\"medium\" />",
            "<Screenshot Path=\"app\\widgets\\Counter\\preview.png\"",
            "<DarkMode><Screenshots><Screenshot Path=\"app\\widgets\\Counter\\preview-dark.png\"",
        )) {
            assertTrue("missing $expected in\n$xml", xml.contains(expected))
        }
        assertFalse(xml, xml.contains("<Size Name=\"large\" />"))

        val yaml = StringBuilder()
        CoreElectronBuilderConfigGenerator.renderWindowsSection(
            yaml = yaml,
            windows =
                EbWindowsSpec(
                    executableName = "Demo",
                    appx =
                        EbAppXSpec(
                            customManifestPath = staged.manifestTemplate.absolutePath,
                            customExtensionsPath = staged.extensions.absolutePath,
                        ),
                ),
            targetFormat = TargetFormat.AppX,
            targetArch = Arch.X64,
        )
        val rendered = yaml.toString()
        assertTrue(rendered, rendered.contains("customManifestPath"))
        assertTrue(rendered, rendered.contains("customExtensionsPath"))
    }

    @Test
    fun `the windows app sdk version maps to its runtime package`() {
        assertEquals(
            WindowsWidgetsPackaging.WindowsAppRuntime("Microsoft.WindowsAppRuntime.1.8", "8000.0.0.0"),
            WindowsWidgetsPackaging.windowsAppRuntime("1.8"),
        )
        assertEquals(
            WindowsWidgetsPackaging.WindowsAppRuntime("Microsoft.WindowsAppRuntime.2", "2.6.0.0"),
            WindowsWidgetsPackaging.windowsAppRuntime("2.6"),
        )
        assertTrue(runCatching { WindowsWidgetsPackaging.windowsAppRuntime("1.1") }.isFailure)
        assertTrue(runCatching { WindowsWidgetsPackaging.windowsAppRuntime("1.8.1") }.isFailure)
    }

    @Test
    fun `the clsid is stable per identity and distinct across apps`() {
        assertEquals(WindowsWidgetsPackaging.clsid("Acme.Demo"), WindowsWidgetsPackaging.clsid("Acme.Demo"))
        assertNotEquals(WindowsWidgetsPackaging.clsid("Acme.Demo"), WindowsWidgetsPackaging.clsid("Acme.Other"))
    }
}
