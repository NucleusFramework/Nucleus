package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.internal.files.CoreJarFlattenOptions
import dev.nucleusframework.desktop.application.internal.files.CoreJarFlattener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

class CoreJarFlattenerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `flattens jars deduplicates services strips signatures and sets Main-Class`() {
        val jarA = tempFolder.newFile("a.jar")
        val jarB = tempFolder.newFile("b.jar")
        writeJar(
            jarA,
            mapOf(
                "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\nMain-Class: old.Main\n".toByteArray(),
                "META-INF/TEST.SF" to "sig".toByteArray(),
                "module-info.class" to byteArrayOf(1, 2),
                "META-INF/services/com.example.Svc" to "com.example.ImplA\n".toByteArray(),
                "com/example/A.txt" to "A".toByteArray(),
            ),
        )
        writeJar(
            jarB,
            mapOf(
                "META-INF/services/com.example.Svc" to "com.example.ImplA\ncom.example.ImplB\n".toByteArray(),
                "com/example/B.txt" to "B".toByteArray(),
            ),
        )

        val out = tempFolder.newFile("uber.jar")
        CoreJarFlattener.flatten(
            jars = listOf(jarA, jarB),
            outputJar = out,
            options =
                CoreJarFlattenOptions(
                    mainClass = "com.example.NewMain",
                    stripSignatures = true,
                    stripModuleInfo = true,
                    preserveManifest = false,
                    deduplicateServices = true,
                    preserveTimestamps = false,
                ),
        )

        JarFile(out).use { jf ->
            assertEquals("com.example.NewMain", jf.manifest.mainAttributes.getValue("Main-Class"))
            assertNull(jf.getJarEntry("META-INF/TEST.SF"))
            assertNull(jf.getJarEntry("module-info.class"))
            assertTrue(jf.getJarEntry("com/example/A.txt") != null)
            assertTrue(jf.getJarEntry("com/example/B.txt") != null)
            val svcLines =
                jf.getInputStream(jf.getJarEntry("META-INF/services/com.example.Svc")).bufferedReader().readLines()
            assertEquals(listOf("com.example.ImplA", "com.example.ImplB"), svcLines)
        }
    }

    @Test
    fun `keeps directory entries once so directories resolve as resources`() {
        val jarA = tempFolder.newFile("dirs-a.jar")
        val jarB = tempFolder.newFile("dirs-b.jar")
        writeJar(jarA, mapOf("assets/" to ByteArray(0), "assets/a.txt" to "A".toByteArray()))
        writeJar(jarB, mapOf("assets/" to ByteArray(0), "assets/b.txt" to "B".toByteArray()))

        for (preserveTimestamps in listOf(true, false)) {
            val out = tempFolder.newFile("dirs-uber-$preserveTimestamps.jar")
            CoreJarFlattener.flatten(
                jars = listOf(jarA, jarB),
                outputJar = out,
                options = CoreJarFlattenOptions(stripModuleInfo = false, preserveTimestamps = preserveTimestamps),
            )
            JarFile(out).use { jf ->
                assertEquals(1, jf.entries().toList().count { it.name == "assets/" })
                assertTrue(jf.getJarEntry("assets/")!!.isDirectory)
                assertTrue(jf.getJarEntry("assets/b.txt") != null)
            }
        }
    }

    private fun writeJar(
        file: File,
        entries: Map<String, ByteArray>,
    ) {
        JarOutputStream(file.outputStream().buffered()).use { jos ->
            for ((name, bytes) in entries) {
                jos.putNextEntry(JarEntry(name))
                jos.write(bytes)
                jos.closeEntry()
            }
        }
    }
}
