package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.AppPropertiesRequest
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.TargetOs
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Properties

class PackagingConfigAdapterTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `Gradle DSL maps to PackagingConfig and produces identical nucleus-app properties`() {
        val project = ProjectBuilder.builder().withName("demo-project").build()
        val app = project.objects.newInstance(JvmApplicationData::class.java)
        app.mainClass = "dev.nucleusframework.demo.MainKt"
        app.nucleusOptimization = true
        app.nucleusOptimizationSettings.mallocArenas = false
        app.nativeDistributions.packageName = "DemoApp"
        app.nativeDistributions.appName = "Demo Display"
        app.nativeDistributions.packageVersion = "3.2.1-beta.1"
        app.nativeDistributions.vendor = "Nucleus"
        app.nativeDistributions.description = "Sample desktop app"
        app.nativeDistributions.macOS.bundleID = "dev.nucleusframework.demo"
        app.nativeDistributions.linux.packageName = "demo-linux"
        app.nativeDistributions.windows.appx.identityName = "Nucleus.Demo"
        app.nativeDistributions.windows.appx.addAutoLaunchExtension = true
        app.nativeDistributions.windows.widgets.widget("Clock") { widget ->
            widget.displayName = "Clock"
        }

        val config = app.toPackagingConfig()
        val linuxOut = tempFolder.newFolder("linux-props")
        val linuxResult =
            NucleusPackaging.generateAppProperties(
                config = config,
                request =
                    AppPropertiesRequest(
                        fallbackAppName = project.name,
                        mainClass = app.mainClass,
                        targetOs = TargetOs.Linux,
                    ),
                outputDir = linuxOut,
            )

        assertNull(linuxResult.metadataJar)
        val props = Properties().apply { linuxResult.propertiesFile.inputStream().use(::load) }
        assertEquals("demo-linux", props["app.id"])
        assertEquals("Demo Display", props["app.name"])
        assertEquals("com.app.DemoApp", props["app.aumid"])
        assertEquals("3.2.1-beta.1", props["app.version"])
        assertEquals("Nucleus", props["app.vendor"])
        assertEquals("Sample desktop app", props["app.description"])
        assertEquals("dev-nucleusframework-demo-MainKt", props["startup.wm.class"])
        assertEquals("demo-linux", props["linux.desktop.entry.id"])
        assertEquals("SlackStartup", props["startup.task.id"])
        val resolvedLinux =
            NucleusPackaging.resolveAppProperties(
                config = config,
                request =
                    AppPropertiesRequest(
                        fallbackAppName = project.name,
                        mainClass = app.mainClass,
                        targetOs = TargetOs.Linux,
                    ),
            )
        assertEquals(resolvedLinux.windowsWidgetsClsid, props["windows.widgets.clsid"])
        assertTrue(java.util.UUID.fromString(props["windows.widgets.clsid"].toString()) != null)
        assertEquals("true", props["optimization.idleGc"])
        assertEquals("true", props["optimization.partialRedraw"])
        assertNull(props["optimization.mallocArenaMax"])

        val macResolved =
            NucleusPackaging.resolveAppProperties(
                config = config,
                request = AppPropertiesRequest(fallbackAppName = project.name, targetOs = TargetOs.MacOS),
            )
        assertEquals("dev.nucleusframework.demo", macResolved.appId)
        assertTrue(macResolved.idleGc)
        assertFalse(macResolved.mallocArenas)
    }

    @Test
    fun `unconfigured version stays null for updater dev mode`() {
        val project = ProjectBuilder.builder().withName("dev-app").build()
        val app = project.objects.newInstance(JvmApplicationData::class.java)

        val resolved =
            NucleusPackaging.resolveAppProperties(
                config = app.toPackagingConfig(),
                request = AppPropertiesRequest(fallbackAppName = project.name, targetOs = TargetOs.Linux),
            )
        assertEquals("dev-app", resolved.appId)
        assertEquals("dev-app", resolved.appName)
        assertEquals("dev-app", resolved.appAumid)
        assertNull(resolved.appVersion)
        assertNull(resolved.startupTaskId)
        assertNull(resolved.windowsWidgetsClsid)
    }
}
