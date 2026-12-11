package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.internal.APP_ID
import dev.nucleusframework.desktop.application.internal.APP_RESOURCES_DIR
import dev.nucleusframework.desktop.application.internal.SKIKO_LIBRARY_PATH
import dev.nucleusframework.desktop.application.internal.files.NUCLEUS_NATIVE_LIBRARY_PATH
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppImageStepTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `stageAppResources merges common, os, and os-arch layers in precedence order`() {
        val src = tempFolder.newFolder("resources-src")
        src.resolve("common").apply {
            mkdirs()
            resolve("shared.txt").writeText("common")
            resolve("override.txt").writeText("from-common")
        }
        src.resolve("linux").apply {
            mkdirs()
            resolve("override.txt").writeText("from-linux")
        }
        src.resolve("linux-x64").apply {
            mkdirs()
            resolve("arch.txt").writeText("x64")
        }
        src.resolve("macos").apply {
            mkdirs()
            resolve("mac-only.txt").writeText("nope")
        }

        val target = tempFolder.newFolder("resources-out")
        NucleusPackaging.stageAppResources(
            sourceDir = src,
            targetDir = target,
            targetOs = TargetOs.Linux,
            targetArch = TargetArch.X64,
        )

        assertEquals("common", target.resolve("shared.txt").readText())
        assertEquals("from-linux", target.resolve("override.txt").readText())
        assertEquals("x64", target.resolve("arch.txt").readText())
        assertFalse(target.resolve("mac-only.txt").exists())
    }

    @Test
    fun `sanitizeJpackageVersion normalizes prerelease suffixes and zero major version`() {
        assertEquals("1.2.3", AppImageStep.sanitizeJpackageVersion("1.2.3-beta.1+build"))
        assertEquals("1.4.2", AppImageStep.sanitizeJpackageVersion("0.4.2"))
        assertEquals("1.0.0", AppImageStep.sanitizeJpackageVersion("invalid"))
    }

    @Test
    fun `buildJavaOptions uses OS-appropriate appId and injects sandbox and native paths`() {
        val dummyDir = tempFolder.newFolder("dummy")
        val dummyJar = tempFolder.newFile("app.jar")
        val config =
            PackagingConfig(
                mainClass = "com.example.MainKt",
                nucleusOptimization = true,
                nativeDistributions =
                    DistributionsConfig(
                        packageName = "MyApp",
                        splashImage = "splash.png",
                        macOS = MacOSConfig(bundleID = "com.mac.only"),
                        linux = LinuxConfig(packageName = "my-linux-app"),
                    ),
            )
        val req =
            AppImageRequest(
                preparedJars = listOf(dummyJar),
                mainJar = dummyJar,
                mainClass = "com.example.MainKt",
                runtimeImageDir = dummyDir,
                javaHome = dummyDir,
                outputDir = dummyDir,
                workDir = dummyDir,
                fallbackAppName = "MyApp",
                sandboxed = true,
                targetOs = TargetOs.Linux,
                targetArch = TargetArch.X64,
            )

        val opts = AppImageStep.buildJavaOptions(config, req, hasUnpackedNucleusNatives = true)
        assertTrue(opts.contains("-D$APP_ID=my-linux-app"))
        assertFalse(opts.contains("-D$APP_ID=com.mac.only"))
        assertTrue(opts.contains("-D$APP_RESOURCES_DIR=\$APPDIR/resources"))
        assertTrue(opts.contains("-D$SKIKO_LIBRARY_PATH=\$APPDIR/resources"))
        assertFalse(opts.any { it.startsWith("-D$NUCLEUS_NATIVE_LIBRARY_PATH=") })
        assertTrue(opts.contains("-splash:\$APPDIR/resources/splash.png"))
        assertTrue(opts.contains("-Djava.library.path=\$APPDIR/resources"))
        assertTrue(opts.contains("-Djna.nounpack=true"))
    }

    @Test
    fun `buildJavaOptions non-sandboxed includes nucleus native path at APPDIR`() {
        val dummyDir = tempFolder.newFolder("dummy-nonsandbox")
        val dummyJar = tempFolder.newFile("app2.jar")
        val config =
            PackagingConfig(
                mainClass = "com.example.MainKt",
                nucleusOptimization = true,
                nativeDistributions = DistributionsConfig(packageName = "DemoApp"),
            )
        val req =
            AppImageRequest(
                preparedJars = listOf(dummyJar),
                mainJar = dummyJar,
                mainClass = "com.example.MainKt",
                runtimeImageDir = dummyDir,
                javaHome = dummyDir,
                outputDir = dummyDir,
                workDir = dummyDir,
                fallbackAppName = "DemoApp",
                sandboxed = false,
                targetOs = TargetOs.Linux,
                targetArch = TargetArch.X64,
            )

        val opts = AppImageStep.buildJavaOptions(config, req, hasUnpackedNucleusNatives = true)
        assertTrue(opts.contains("-D$SKIKO_LIBRARY_PATH=\$APPDIR"))
        assertTrue(opts.contains("-D$NUCLEUS_NATIVE_LIBRARY_PATH=\$APPDIR"))
        assertTrue(opts.contains("-XX:+UseSerialGC"))
        assertTrue(opts.contains("-Xms32m"))
    }
}
