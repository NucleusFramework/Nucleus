package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.internal.files.normalizedPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CoreProguardTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `plans jar mappings and writes proguard config files`() {
        val outDir = tempFolder.newFolder("pg-out")
        val mainJar = tempFolder.newFile("app.jar")
        val depJar = tempFolder.newFile("dep.jar")
        val extraFile = tempFolder.newFile("notice.txt").apply { writeText("hello") }
        val destMain = outDir.resolve("app.jar")

        val plan =
            CoreProguard.planJarMappings(
                inputFiles = listOf(mainJar, depJar, extraFile),
                mainJar = mainJar,
                destinationMainJar = destMain,
                destinationDir = outDir,
                joinOutputJars = true,
                preserveMainJarCanonically = true,
            )
        assertEquals(listOf(destMain), plan.outputJars)
        assertTrue(outDir.resolve("notice.txt").isFile)

        val work = tempFolder.newFolder("pg-work")
        val jarsCfg = work.resolve("jars.pro")
        CoreProguard.writeJarsConfig(jarsCfg, plan, destMain, joinOutputJars = true, listOf("-libraryjars 'rt.jar'"))
        val jarsText = jarsCfg.readText()
        assertTrue(jarsText.contains("-injars '${mainJar.canonicalFile.normalizedPath()}'"))
        assertTrue(jarsText.contains("-outjars '${destMain.normalizedPath()}'"))
        assertTrue(jarsText.contains("-libraryjars 'rt.jar'"))

        val rootCfg = work.resolve("root.pro")
        CoreProguard.writeRootConfig(
            file = rootCfg,
            mainClass = "com.example.MainKt",
            dontObfuscate = true,
            dontOptimize = false,
            includeFiles = listOf(jarsCfg),
        )
        val rootText = rootCfg.readText()
        assertTrue(rootText.contains("-dontobfuscate"))
        assertFalse(rootText.contains("-dontoptimize"))
        assertTrue(rootText.contains("keep public class com.example.MainKt"))

        val jvmArgs = CoreProguard.buildJvmArgs("1g", listOf(depJar), rootCfg, verbose = true, useAtArgFile = true)
        assertTrue(jvmArgs.contains("-Xmx1g"))
        assertTrue(jvmArgs.contains("-verbose"))
        assertTrue(jvmArgs.contains("@${rootCfg.absolutePath}"))
    }
}
