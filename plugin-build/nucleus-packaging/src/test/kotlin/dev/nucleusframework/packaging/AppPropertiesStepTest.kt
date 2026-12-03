package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.internal.NUCLEUS_IDLE_GC_RESOURCE_KEY
import dev.nucleusframework.desktop.application.internal.NUCLEUS_MALLOC_ARENA_MAX_RESOURCE_KEY
import dev.nucleusframework.desktop.application.internal.NUCLEUS_PARTIAL_REDRAW_RESOURCE_KEY
import dev.nucleusframework.desktop.application.internal.NucleusAppPropertiesWriter
import dev.nucleusframework.desktop.application.internal.windowsWidgetsClsid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Properties
import java.util.jar.JarFile

class AppPropertiesStepTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `resolves platform-specific appId and version across OSes`() {
        val config =
            PackagingConfig(
                mainClass = "com.example.AppKt",
                nativeDistributions =
                    DistributionsConfig(
                        packageName = "root-pkg",
                        appName = "Root App",
                        packageVersion = "1.2.3",
                        macOS = MacOSConfig(bundleID = "com.example.mac", packageName = "mac-pkg", packageVersion = "2.0.0"),
                        linux = LinuxConfig(packageName = "linux-pkg", packageVersion = "1.2.3-rc1"),
                        windows = WindowsConfig(packageName = "win-pkg", packageVersion = "1.2.4"),
                    ),
            )

        val mac =
            NucleusPackaging.resolveAppProperties(
                config,
                AppPropertiesRequest(fallbackAppName = "fallback", targetOs = TargetOs.MacOS),
            )
        assertEquals("com.example.mac", mac.appId)
        assertEquals("2.0.0", mac.appVersion)
        assertEquals("com.app.root-pkg", mac.appAumid)

        val linux =
            NucleusPackaging.resolveAppProperties(
                config,
                AppPropertiesRequest(fallbackAppName = "fallback", targetOs = TargetOs.Linux),
            )
        assertEquals("linux-pkg", linux.appId)
        assertEquals("1.2.3-rc1", linux.appVersion)
        assertEquals("linux-pkg", linux.linuxDesktopEntryId)
        assertEquals("com-example-AppKt", linux.startupWmClass)

        val windows =
            NucleusPackaging.resolveAppProperties(
                config,
                AppPropertiesRequest(fallbackAppName = "fallback", targetOs = TargetOs.Windows),
            )
        assertEquals("win-pkg", windows.appId)
        assertEquals("1.2.4", windows.appVersion)
        assertEquals("com.app.root-pkg", windows.appAumid)
    }

    @Test
    fun `omits appVersion when unconfigured so auto-updater stays in dev mode`() {
        val resolved =
            NucleusPackaging.resolveAppProperties(
                PackagingConfig(),
                AppPropertiesRequest(fallbackAppName = "demo-proj", targetOs = TargetOs.Linux),
            )
        assertEquals("demo-proj", resolved.appId)
        assertEquals("demo-proj", resolved.appName)
        assertEquals("demo-proj", resolved.appAumid)
        assertNull(resolved.appVersion)
        assertNull(resolved.startupWmClass)
        assertNull(resolved.linuxDesktopEntryId)
        assertNull(resolved.startupTaskId)
        assertNull(resolved.windowsWidgetsClsid)
    }

    @Test
    fun `resolves fallbackVersion, startupTaskId, widgets CLSID, and optimization overrides`() {
        val config =
            PackagingConfig(
                mainClass = "com.acme.MainKt",
                nucleusOptimization = true,
                optimization = OptimizationConfig(partialRedraw = false),
                nativeDistributions =
                    DistributionsConfig(
                        packageName = "acme-app",
                        vendor = "Acme Corp",
                        description = "Café desktop",
                        windows =
                            WindowsConfig(
                                appx =
                                    AppXConfig(
                                        identityName = "Acme.App",
                                        addAutoLaunchExtension = true,
                                    ),
                                widgets =
                                    WindowsWidgetsConfig(
                                        definitions = listOf(WindowsWidgetDefinitionConfig(id = "Counter", displayName = "Counter")),
                                    ),
                            ),
                    ),
            )

        val resolved =
            NucleusPackaging.resolveAppProperties(
                config,
                AppPropertiesRequest(
                    fallbackAppName = "fallback",
                    fallbackVersion = "0.9.0",
                    targetOs = TargetOs.Windows,
                ),
            )
        assertEquals("0.9.0", resolved.appVersion)
        assertEquals("SlackStartup", resolved.startupTaskId)
        assertEquals(windowsWidgetsClsid("Acme.App").toString(), resolved.windowsWidgetsClsid)
        assertTrue(resolved.idleGc)
        assertFalse(resolved.partialRedraw)
        assertTrue(resolved.mallocArenas)
    }

    @Test
    fun `generates directory only when createMetadataJar is false and jar when true`() {
        val config =
            PackagingConfig(
                mainClass = "com.example.MainKt",
                nucleusOptimization = true,
                nativeDistributions =
                    DistributionsConfig(
                        packageName = "my-app",
                        appName = "My App",
                        packageVersion = "2.1.0",
                        vendor = "Acme",
                        description = "Über App",
                        windows =
                            WindowsConfig(
                                appx =
                                    AppXConfig(
                                        addAutoLaunchExtension = true,
                                        startupTaskId = "CustomStartup",
                                    ),
                                widgets = WindowsWidgetsConfig(enabled = true, clsid = "{1234-5678}"),
                            ),
                    ),
            )

        val dirOnlyOut = tempFolder.newFolder("dir-only")
        val dirOnlyResult =
            NucleusPackaging.generateAppProperties(
                config = config,
                request = AppPropertiesRequest(fallbackAppName = "fallback", targetOs = TargetOs.Linux, createMetadataJar = false),
                outputDir = dirOnlyOut,
            )
        assertNull(dirOnlyResult.metadataJar)
        assertTrue(dirOnlyResult.propertiesFile.isFile)
        assertFalse(dirOnlyOut.resolve(NucleusAppPropertiesWriter.METADATA_JAR_NAME).exists())

        val props = Properties().apply { dirOnlyResult.propertiesFile.inputStream().use(::load) }
        assertEquals("my-app", props["app.id"])
        assertEquals("2.1.0", props["app.version"])
        assertEquals("Über App", props["app.description"])
        assertEquals("CustomStartup", props["startup.task.id"])
        assertEquals("{1234-5678}", props["windows.widgets.clsid"])
        assertEquals("true", props[NUCLEUS_IDLE_GC_RESOURCE_KEY])
        assertEquals("true", props[NUCLEUS_PARTIAL_REDRAW_RESOURCE_KEY])
        assertEquals("2", props[NUCLEUS_MALLOC_ARENA_MAX_RESOURCE_KEY])

        val withJarOut = tempFolder.newFolder("with-jar")
        val withJarResult =
            NucleusPackaging.generateAppProperties(
                config = config,
                request = AppPropertiesRequest(fallbackAppName = "fallback", targetOs = TargetOs.Linux, createMetadataJar = true),
                outputDir = withJarOut,
            )
        val jarFile = withJarResult.metadataJar
        assertNotNull(jarFile)
        JarFile(jarFile!!).use { jf ->
            val entry = jf.getJarEntry(NucleusAppPropertiesWriter.RESOURCE_ENTRY)
            assertNotNull(entry)
            val jarProps = Properties().apply { jf.getInputStream(entry).use(::load) }
            assertEquals(props, jarProps)
        }
    }
}
