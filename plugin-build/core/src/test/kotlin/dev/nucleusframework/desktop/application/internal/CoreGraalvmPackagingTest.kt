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
}
