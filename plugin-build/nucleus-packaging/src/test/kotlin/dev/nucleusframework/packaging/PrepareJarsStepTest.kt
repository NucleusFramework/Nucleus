package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.internal.NucleusAppPropertiesWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

class PrepareJarsStepTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `cleanNativeLibs keeps target OS and arch binaries and strips foreign ones`() {
        val jar = tempFolder.newFile("mixed.jar")
        val elfX64 =
            ByteArray(64).apply {
                this[0] = 0x7F
                this[1] = 'E'.code.toByte()
                this[2] = 'L'.code.toByte()
                this[3] = 'F'.code.toByte()
                this[4] = 2
                this[5] = 1
                this[18] = 0x3E
            }
        val elfArm64 = elfX64.copyOf().apply { this[18] = 0xB7.toByte() }
        writeJar(
            jar,
            mapOf(
                "native/linux-x64/libfoo.so" to elfX64,
                "native/linux-arm64/libfoo.so" to elfArm64,
                "com/example/Keep.txt" to "ok".toByteArray(),
            ),
        )

        val cleaned =
            NucleusPackaging.cleanNativeLibs(
                jars = listOf(jar),
                outputDir = tempFolder.newFolder("cleaned"),
                targetOs = TargetOs.Linux,
                targetArch = TargetArch.X64,
            )

        JarFile(cleaned.single()).use { jf ->
            assertNotNull(jf.getJarEntry("native/linux-x64/libfoo.so"))
            assertNotNull(jf.getJarEntry("com/example/Keep.txt"))
            assertNull(jf.getJarEntry("native/linux-arm64/libfoo.so"))
        }
    }

    @Test
    fun `prepareJars injects metadata jar, cleans natives, and flattens when singleJar is enabled`() {
        val mainJar = tempFolder.newFile("app.jar")
        writeJar(
            mainJar,
            mapOf(
                "com/example/Main.txt" to "main".toByteArray(),
                "META-INF/services/com.example.Spi" to "com.example.ImplA\n".toByteArray(),
            ),
        )
        val libJar = tempFolder.newFile("lib.jar")
        writeJar(
            libJar,
            mapOf(
                "META-INF/services/com.example.Spi" to "com.example.ImplB\n".toByteArray(),
            ),
        )

        val config =
            PackagingConfig(
                mainClass = "com.example.MainKt",
                nucleusOptimization = true,
                nativeDistributions =
                    DistributionsConfig(
                        packageName = "demo-app",
                        packageVersion = "1.2.3",
                        cleanupNativeLibs = true,
                    ),
            )
        val result =
            NucleusPackaging.prepareJars(
                config = config,
                request =
                    PrepareJarsRequest(
                        runtimeJars = listOf(mainJar, libJar),
                        mainJar = mainJar,
                        mainClass = "com.example.MainKt",
                        fallbackAppName = "demo-app",
                        workDir = tempFolder.newFolder("work"),
                        targetOs = TargetOs.Linux,
                        targetArch = TargetArch.X64,
                    ),
            )

        assertNotNull(result.metadataJar)
        assertNull(result.sandboxNativesDir)
        assertEquals(1, result.jars.size)
        assertEquals(result.jars.single(), result.mainJar)
        assertTrue(result.mainJar.isFile)

        JarFile(result.mainJar).use { jf ->
            assertEquals("com.example.MainKt", jf.manifest.mainAttributes.getValue("Main-Class"))
            assertNotNull(jf.getJarEntry(NucleusAppPropertiesWriter.RESOURCE_ENTRY))
            val services =
                jf.getInputStream(jf.getJarEntry("META-INF/services/com.example.Spi")).bufferedReader().readLines()
            assertEquals(listOf("com.example.ImplA", "com.example.ImplB"), services)
        }
    }

    @Test
    fun `prepareSandboxedJars injects bundled sandbox shim jar without plugin classpath`() {
        val libJar = tempFolder.newFile("native-lib.jar")
        writeJar(
            libJar,
            mapOf(
                "jni/linux/libdemo.so" to ByteArray(32) { it.toByte() },
                "com/example/Keep.txt" to "ok".toByteArray(),
            ),
        )

        val outDir = tempFolder.newFolder("sandbox-jars")
        val manifestDir = tempFolder.newFolder("sandbox-manifest")
        val extractDir = tempFolder.newFolder("sandbox-natives")

        val result =
            NucleusPackaging.prepareSandboxedJars(
                SandboxJarsRequest(
                    jars = listOf(libJar),
                    outputDir = outDir,
                    manifestOutputDir = manifestDir,
                    extractNativesDir = extractDir,
                    mainJar = libJar,
                ),
            )

        val shimJar = result.rewrittenJars.first { it.name == "nucleus-sandbox-shim.jar" }
        assertTrue(shimJar.isFile)
        assertEquals(1, result.markedNativeLibs)
        assertTrue(result.manifestFile.isFile)
        assertTrue(extractDir.resolve("libdemo.so").isFile)
        JarFile(shimJar).use { jf ->
            assertNotNull(jf.getJarEntry("dev/nucleusframework/sandbox/NucleusSandboxLoader.class"))
        }
    }

    private fun writeJar(
        target: File,
        entries: Map<String, ByteArray>,
    ) {
        JarOutputStream(FileOutputStream(target)).use { jos ->
            for ((name, bytes) in entries) {
                jos.putNextEntry(JarEntry(name))
                jos.write(bytes)
                jos.closeEntry()
            }
        }
    }
}
