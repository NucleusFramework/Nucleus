package dev.nucleusframework.desktop.application.internal.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * What storing a JAR uncompressed may change: only how its entries are compressed. Names, order,
 * contents, timestamps and comments stay, and the same input always yields the same bytes, so a
 * differential update keeps reusing the JAR's blocks.
 */
class StoredJarFileCopyingProcessorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val processor = StoredJarFileCopyingProcessor(SimpleFileCopyingProcessor)

    @Test
    fun `a deflated jar comes out with every entry stored and the same contents`() {
        val source = jar("app.jar", ENTRIES)
        val target = File(tmp.newFolder("out"), source.name)

        processor.copy(source, target)

        assertFalse("the fixture must start deflated", source.isStoredJar())
        assertTrue("every entry must be stored", target.isStoredJar())
        assertEquals("names, order and contents must survive", contents(source), contents(target))
        assertEquals("entry timestamps must survive", timestamps(source), timestamps(target))
        assertEquals("the entry comment must survive", "the main class", comment(target, "a/A.class"))
    }

    @Test
    fun `storing the same jar twice yields the same bytes`() {
        val source = jar("stable.jar", ENTRIES)
        val first = File(tmp.newFolder("first"), source.name)
        val second = File(tmp.newFolder("second"), source.name)

        processor.copy(source, first)
        Thread.sleep(CLOCK_TICK_MS) // a timestamp taken from the clock would now differ
        processor.copy(source, second)

        assertTrue("two builds must produce the same jar", first.readBytes().contentEquals(second.readBytes()))
    }

    @Test
    fun `a jar already stored is copied byte-for-byte`() {
        val stored = File(tmp.newFolder(), "stored.jar").also { storeJarUncompressed(jar("in.jar", ENTRIES), it) }
        val target = File(tmp.newFolder("out"), stored.name)

        processor.copy(stored, target)

        assertTrue("an already stored jar must not be rewritten", stored.readBytes().contentEquals(target.readBytes()))
    }

    @Test
    fun `other files are left as the delegate copied them`() {
        val source = File(tmp.newFolder(), "libfoo.so").apply { writeText("ELF") }
        val target = File(tmp.newFolder("out"), source.name)

        processor.copy(source, target)

        assertEquals("ELF", target.readText())
    }

    private fun jar(
        name: String,
        entries: List<Pair<String, String>>,
    ): File =
        File(tmp.newFolder(), name).also { file ->
            ZipOutputStream(file.outputStream().buffered()).use { zos ->
                entries.forEach { (path, content) ->
                    val entry =
                        ZipEntry(path).apply {
                            time = ENTRY_TIME
                            if (path == "a/A.class") comment = "the main class"
                        }
                    zos.putNextEntry(entry)
                    zos.write(content.toByteArray())
                    zos.closeEntry()
                }
            }
        }

    private fun contents(jar: File): List<Pair<String, String>> =
        ZipFile(jar).use { zip ->
            zip
                .entries()
                .asSequence()
                .map { it.name to zip.getInputStream(it).use { s -> String(s.readBytes()) } }
                .toList()
        }

    private fun timestamps(jar: File): Map<String, Long> =
        ZipFile(jar).use { zip -> zip.entries().asSequence().associate { it.name to it.time } }

    private fun comment(
        jar: File,
        name: String,
    ): String? = ZipFile(jar).use { it.getEntry(name).comment }

    private companion object {
        val ENTRIES =
            listOf(
                "META-INF/" to "",
                "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\nMain-Class: a.A\n",
                "a/A.class" to "class A { }".repeat(50),
                "a/B.class" to "class B { }".repeat(50),
            )

        /** A fixed, non-current instant, so a rewritten entry cannot pass by coincidence. */
        const val ENTRY_TIME = 1_600_000_000_000L

        /** Two seconds: the DOS timestamp a ZIP entry carries has a two-second resolution. */
        const val CLOCK_TICK_MS = 2_100L
    }
}
