package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.GarbageCollector
import dev.nucleusframework.desktop.application.internal.APP_EXECUTABLE_TYPE
import dev.nucleusframework.desktop.application.internal.APP_ID
import dev.nucleusframework.desktop.application.internal.APP_RESOURCES_DIR
import dev.nucleusframework.desktop.application.internal.CONFIGURE_SWING_GLOBALS
import dev.nucleusframework.desktop.application.internal.EXECUTABLE_TYPE_DEV
import dev.nucleusframework.desktop.application.internal.NucleusDebugFlags
import dev.nucleusframework.desktop.application.internal.OPTIMIZED_IDLE_GC_FLAG
import dev.nucleusframework.desktop.application.internal.OPTIMIZED_MALLOC_ARENA_MAX_FLAG
import dev.nucleusframework.desktop.application.internal.OPTIMIZED_MAX_RAM_PERCENTAGE
import dev.nucleusframework.desktop.application.internal.OPTIMIZED_PARTIAL_REDRAW_FLAG
import dev.nucleusframework.desktop.application.internal.OPTIMIZED_XMS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RunJvmArgsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `effectiveJvmArgs applies optimizations without clobbering explicit GC or heap flags`() {
        val config =
            PackagingConfig(
                nucleusOptimization = true,
                jvmArgs = listOf("-XX:+UseZGC", "-Xms128m"),
            )
        val args = NucleusPackaging.effectiveJvmArgs(config)
        assertFalse(args.contains("-XX:+UseSerialGC"))
        assertFalse(args.contains(OPTIMIZED_XMS))
        assertTrue(args.contains(OPTIMIZED_MAX_RAM_PERCENTAGE))
        assertTrue(args.contains(OPTIMIZED_IDLE_GC_FLAG))
        assertTrue(args.contains(OPTIMIZED_PARTIAL_REDRAW_FLAG))
        assertTrue(args.contains(OPTIMIZED_MALLOC_ARENA_MAX_FLAG))
        assertTrue(args.contains("-XX:+UseZGC"))
        assertTrue(args.contains("-Xms128m"))
    }

    @Test
    fun `runJvmArgs injects macOS opens, Dock properties, resources dir, splash, and debug flags`() {
        val resourcesDir = tempFolder.newFolder("app-resources")
        val splashFile = resourcesDir.resolve("splash.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val projectDir = tempFolder.newFolder("project")
        val iconFile = projectDir.resolve("icon.icns").apply { writeBytes(byteArrayOf(4, 5, 6)) }

        val config =
            PackagingConfig(
                nucleusOptimization = true,
                garbageCollector = GarbageCollector.G1,
                jvmArgs = listOf("-Dcustom=1"),
                debug = DebugConfig(partialRedrawTint = true, recompositionOverlay = true, recompositionTop = 5),
                nativeDistributions =
                    DistributionsConfig(
                        packageName = "MyApp",
                        appName = "My Display",
                        splashImage = "splash.png",
                        macOS = MacOSConfig(bundleID = "com.example.myapp", iconFile = "icon.icns"),
                    ),
            )

        val warnings = mutableListOf<String>()
        val logger =
            object : NucleusLogger {
                override fun lifecycle(message: String) = Unit

                override fun info(message: String) = Unit

                override fun debug(message: String) = Unit

                override fun warn(message: String) {
                    warnings += message
                }

                override fun error(message: String) = Unit
            }

        val args =
            NucleusPackaging.runJvmArgs(
                config = config,
                request =
                    RunJvmArgsRequest(
                        fallbackAppName = "fallback",
                        projectDir = projectDir,
                        appResourcesDir = resourcesDir,
                        targetOs = TargetOs.MacOS,
                        debugSwitches = setOf("stats", "unknownSwitch"),
                        extraSystemProperties = mapOf("nucleus.updater.simulate" to "update"),
                    ),
                services = PackagingServices(logger = logger),
            )

        assertTrue(args.contains("-D$CONFIGURE_SWING_GLOBALS=true"))
        assertTrue(args.contains("--enable-native-access=ALL-UNNAMED"))
        assertTrue(args.contains("--add-opens=java.desktop/sun.awt=ALL-UNNAMED"))
        assertTrue(args.contains("-XX:+UseG1GC"))
        assertTrue(args.contains("-D$APP_EXECUTABLE_TYPE=$EXECUTABLE_TYPE_DEV"))
        assertTrue(args.contains("-D$APP_ID=com.example.myapp"))
        assertTrue(args.contains("-Dnucleus.updater.simulate=update"))
        assertTrue(args.contains("-Dapple.awt.application.name=My Display"))
        assertTrue(args.contains("-Xdock:icon=${iconFile.absolutePath}"))
        assertTrue(args.contains("-Dcustom=1"))
        assertTrue(args.contains("-D${NucleusDebugFlags.PARTIAL_REDRAW_TINT_PROPERTY}=true"))
        assertTrue(args.contains("-D${NucleusDebugFlags.PARTIAL_REDRAW_STATS_PROPERTY}=true"))
        assertTrue(args.contains("-D${NucleusDebugFlags.RECOMPOSITION_PROPERTY}=true"))
        assertTrue(args.contains("-D${NucleusDebugFlags.RECOMPOSITION_TOP_PROPERTY}=5"))
        assertTrue(args.contains("-D$APP_RESOURCES_DIR=${resourcesDir.absolutePath}"))
        assertTrue(args.contains("-splash:${splashFile.absolutePath}"))
        assertEquals(1, warnings.size)
        assertTrue(warnings.single().contains("unknownSwitch"))
    }

    @Test
    fun `runJvmArgs omits macOS opens and warns when partial redraw debug is used while off`() {
        val warnings = mutableListOf<String>()
        val logger =
            object : NucleusLogger {
                override fun lifecycle(message: String) = Unit

                override fun info(message: String) = Unit

                override fun debug(message: String) = Unit

                override fun warn(message: String) {
                    warnings += message
                }

                override fun error(message: String) = Unit
            }

        val args =
            NucleusPackaging.runJvmArgs(
                config = PackagingConfig(nucleusOptimization = false),
                request =
                    RunJvmArgsRequest(
                        fallbackAppName = "demo",
                        targetOs = TargetOs.Linux,
                        debugSwitches = setOf("verify"),
                    ),
                services = PackagingServices(logger = logger),
            )
        assertFalse(args.any { it.startsWith("--add-opens=java.desktop/sun.lwawt") })
        assertTrue(args.contains("-D${NucleusDebugFlags.PARTIAL_REDRAW_VERIFY_PROPERTY}=true"))
        assertEquals(1, warnings.size)
        assertTrue(warnings.single().contains("partial redraw"))
    }
}
