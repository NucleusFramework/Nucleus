package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.OS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class CoreGraalvmPackagingTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `copies gui companion libs and extracts skiko for target platform`() {
        val graalHome = tempFolder.newFolder("graal")
        graalHome.resolve("lib/server").mkdirs()
        graalHome.resolve("lib/libawt.so").writeText("awt")
        graalHome.resolve("lib/server/libjvm.so").writeText("jvm")
        graalHome.resolve("lib/fontconfig.bfc").writeText("fc")

        val distDir = tempFolder.newFolder("dist")
        CoreGraalvmPackaging.copyGuiCompanionLibs(graalHome, distDir, os = OS.Linux)
        assertTrue(distDir.resolve("libawt.so").isFile)
        assertTrue(distDir.resolve("libjvm.so").isFile)
        assertTrue(distDir.resolve("lib/fontconfig.bfc").isFile)

        val uberJar = tempFolder.newFile("uber.jar")
        JarOutputStream(uberJar.outputStream().buffered()).use { jos ->
            jos.putNextEntry(JarEntry("libskiko-linux-x64.so"))
            jos.write("skiko".toByteArray())
            jos.closeEntry()
        }
        CoreGraalvmPackaging.extractSkikoAndIcuForGraalvm(uberJar, distDir, os = OS.Linux, arch = Arch.X64)
        assertEquals("skiko", distDir.resolve("lib/libskiko-linux-x64.so").readText())
    }

    @Test
    fun `bundleWindowsCRuntime copies DLLs from sourceDir override`() {
        val crtDir = tempFolder.newFolder("msvc-crt")
        crtDir.resolve("vcruntime140.dll").writeText("vc140")
        crtDir.resolve("msvcp140.dll").writeText("msvcp")
        val graalHome = tempFolder.newFolder("graal-win")
        val outDir = tempFolder.newFolder("win-dist")

        val warnings = mutableListOf<String>()
        val logger =
            object : dev.nucleusframework.packaging.NucleusLogger {
                override fun lifecycle(message: String) = Unit

                override fun info(message: String) = Unit

                override fun debug(message: String) = Unit

                override fun warn(message: String) {
                    warnings += message
                }

                override fun error(message: String) = Unit
            }

        CoreGraalvmPackaging.bundleWindowsCRuntime(
            dlls = listOf("vcruntime140.dll", "missing.dll"),
            sourceDir = crtDir,
            graalHome = graalHome,
            outputDir = outDir,
            archId = "x64",
            logger = logger,
        )
        assertEquals("vc140", outDir.resolve("vcruntime140.dll").readText())
        assertTrue(warnings.any { it.contains("missing.dll") })
    }
}
