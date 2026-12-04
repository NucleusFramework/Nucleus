package dev.nucleusframework.desktop.application.internal

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArtifactCoordinatesInferenceTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun repositoryZip(vararg modules: String): File {
        val zip = tmp.newFile("repo.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("index.json"))
            out.closeEntry()
            for (module in modules) {
                out.putNextEntry(ZipEntry("$module/index.json"))
                out.write("[]".toByteArray())
                out.closeEntry()
            }
        }
        return zip
    }

    private fun emptyJar(
        dir: File,
        name: String,
    ): File {
        dir.mkdirs()
        val jar = File(dir, name)
        ZipOutputStream(jar.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("META-INF/MANIFEST.MF"))
            out.closeEntry()
        }
        return jar
    }

    @Test
    fun `file name is matched to the single group publishing the artifact`() {
        val repo =
            repositoryZip(
                "org.jetbrains.kotlinx/kotlinx-datetime-jvm",
                "org.jetbrains/annotations",
                "com.example/annotations",
            )
        val lib = tmp.newFolder("BOOT-INF", "lib")
        val jars =
            listOf(
                emptyJar(lib, "kotlinx-datetime-jvm-0.7.1.jar"),
                // Published under two groups in the repository: skipped, not guessed.
                emptyJar(lib, "annotations-26.0.2.jar"),
                // Not in the repository at all.
                emptyJar(lib, "skiko-awt-0.9.4.jar"),
            )

        assertEquals(
            listOf("org.jetbrains.kotlinx:kotlinx-datetime-jvm:0.7.1"),
            inferArtifactCoordinates(jars, repo),
        )
    }

    @Test
    fun `cache path coordinates win over the file name`() {
        val repo = repositoryZip("com.other/okio-jvm")
        val cached =
            emptyJar(
                File(tmp.root, "modules-2/files-2.1/com.squareup.okio/okio-jvm/3.9.0/abc123"),
                "okio-jvm-3.9.0.jar",
            )

        assertEquals(
            listOf("com.squareup.okio:okio-jvm:3.9.0"),
            inferArtifactCoordinates(listOf(cached), repo),
        )
    }

    @Test
    fun `coordinate strings are parsed and malformed ones skipped`() {
        assertEquals(
            listOf(ArtifactCoordinates("org.example", "lib", "1.2.3")),
            parseArtifactCoordinateStrings(listOf("org.example:lib:1.2.3", "broken", "a::1")),
        )
    }
}
