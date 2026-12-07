package dev.nucleusframework.desktop.application.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AotArgFileSupportTest {
    @get:Rule
    val tmpDir = TemporaryFolder()

    @Test
    fun `buildAotJavaArgs preserves expected argument order`() {
        val aotCacheFile = tmpDir.newFile("app.aot")
        val args =
            CoreAotCache.buildAotJavaArgs(
                classpath = "/tmp/lib/a.jar:/tmp/lib/b.jar",
                javaOptions = listOf("-Xmx1g", "-Dfoo=bar"),
                mainClass = "com.example.Main",
                aotCacheFile = aotCacheFile,
            )

        assertEquals("-XX:AOTCacheOutput=${aotCacheFile.absolutePath}", args[0])
        assertEquals("-Dnucleus.aot.mode=training", args[1])
        assertEquals("-Dnucleus.tao.fatalErrorDialog=false", args[2])
        assertEquals("-cp", args[3])
        assertEquals("/tmp/lib/a.jar:/tmp/lib/b.jar", args[4])
        assertEquals("-Xmx1g", args[5])
        assertEquals("-Dfoo=bar", args[6])
        assertEquals("com.example.Main", args[7])
    }

    @Test
    fun `buildAotJavaArgs inserts tuning args right after the cache output`() {
        val aotCacheFile = tmpDir.newFile("tuned.aot")
        val args =
            CoreAotCache.buildAotJavaArgs(
                classpath = "/tmp/lib/a.jar",
                javaOptions = listOf("-Xmx1g"),
                mainClass = "com.example.Main",
                aotCacheFile = aotCacheFile,
                tuningArgs = listOf("-XX:+UnlockDiagnosticVMOptions", "-XX:-AOTAdapterCaching"),
            )

        assertEquals("-XX:AOTCacheOutput=${aotCacheFile.absolutePath}", args[0])
        assertEquals("-XX:+UnlockDiagnosticVMOptions", args[1])
        assertEquals("-XX:-AOTAdapterCaching", args[2])
        assertEquals("-Dnucleus.aot.mode=training", args[3])
        assertEquals("-Dnucleus.tao.fatalErrorDialog=false", args[4])
        assertEquals("com.example.Main", args.last())
    }

    @Test
    fun `buildAotAdapterCachingArgs disables adapter caching by default and keeps it when opted in`() {
        assertEquals(
            listOf("-XX:+UnlockDiagnosticVMOptions", "-XX:-AOTAdapterCaching"),
            CoreAotCache.buildAotAdapterCachingArgs(adapterCaching = false),
        )
        assertEquals(emptyList<String>(), CoreAotCache.buildAotAdapterCachingArgs(adapterCaching = true))
    }

    @Test
    fun `buildAotTrainingTuningArgs keeps portability flags before user args`() {
        val args =
            CoreAotCache.buildAotTrainingTuningArgs(
                adapterCachingArgs = CoreAotCache.buildAotAdapterCachingArgs(adapterCaching = false),
                extraArgs = listOf("-Dfoo=bar"),
            )

        assertEquals(
            listOf("-XX:+UnlockDiagnosticVMOptions", "-XX:-AOTAdapterCaching", "-Dfoo=bar"),
            args,
        )
    }

    @Test
    fun `buildAotTrainingTuningArgs stays empty in native mode without user args`() {
        val args =
            CoreAotCache.buildAotTrainingTuningArgs(
                adapterCachingArgs = CoreAotCache.buildAotAdapterCachingArgs(adapterCaching = true),
                extraArgs = emptyList(),
            )

        assertEquals(emptyList<String>(), args)
    }

    @Test
    fun `escapeArgForArgFile quotes and escapes whitespace quotes and backslashes`() {
        val escaped = CoreArgFile.escapeToken("-Dfoo=\"C:\\Program Files\\Nucleus\"")

        assertEquals("\"-Dfoo=\\\"C:\\\\Program Files\\\\Nucleus\\\"\"", escaped)
    }

    @Test
    fun `escapeArgForArgFile quotes empty string`() {
        assertEquals("\"\"", CoreArgFile.escapeToken(""))
    }

    @Test
    fun `writeJavaArgFile writes utf8 escaped args one per line`() {
        val file = tmpDir.newFile("nucleus-aot.args")
        val args =
            listOf(
                "-Xmx1g",
                "-cp",
                "C:\\Program Files\\Nucleus\\lib\\a.jar;D:\\项目\\b.jar",
                "-Dfoo=\"a b\"",
                "com.example.Main",
            )

        CoreArgFile.writeArgFile(file, args)

        val lines = file.readLines(Charsets.UTF_8)
        assertEquals(args.size, lines.size)
        assertEquals("\"-Xmx1g\"", lines[0])
        assertEquals("\"-cp\"", lines[1])
        assertEquals("\"C:\\\\Program Files\\\\Nucleus\\\\lib\\\\a.jar;D:\\\\项目\\\\b.jar\"", lines[2])
        assertEquals("\"-Dfoo=\\\"a b\\\"\"", lines[3])
        assertEquals("\"com.example.Main\"", lines[4])
    }

    @Test
    fun `writeJavaArgFile escapes windows path with backslashes but no spaces`() {
        val file = tmpDir.newFile("nucleus-aot-nospace.args")

        CoreArgFile.writeArgFile(file, listOf("C:\\Windows\\System32"))

        val lines = file.readLines(Charsets.UTF_8)
        assertEquals(1, lines.size)
        assertEquals("\"C:\\\\Windows\\\\System32\"", lines[0])
    }

    @Test
    fun `escapeArgForArgFile rejects newline characters`() {
        assertThrows(IllegalArgumentException::class.java) {
            CoreArgFile.escapeToken("line1\nline2")
        }
    }

    @Test
    fun `buildAotTempFileCandidateDirs keeps deterministic order and de-duplicates`() {
        val appDir = tmpDir.newFolder("app")
        val aotDir = tmpDir.newFolder("aot")
        val aotFile = File(aotDir, "app.aot")

        val dirs =
            CoreAotCache.buildAotTempFileCandidateDirs(
                appDir = appDir,
                aotCacheFile = aotFile,
                tmpDirPath = appDir.absolutePath,
            )

        assertEquals(2, dirs.size)
        assertEquals(appDir.absoluteFile, dirs[0])
        assertEquals(aotDir.absoluteFile, dirs[1])
    }

    @Test
    fun `createAotTempFileWithFallback falls back when earlier directory is not writable`() {
        val writableDir = tmpDir.newFolder("writable")
        val impossibleDir = File(writableDir, "missing-parent/child")

        val tempFile =
            CoreAotCache.createAotTempFileWithFallback(
                prefix = "nucleus-aot-",
                suffix = ".args",
                candidateDirs = listOf(impossibleDir, writableDir),
            )

        assertTrue(tempFile.exists())
        assertEquals(writableDir.absoluteFile, tempFile.parentFile.absoluteFile)
    }
}
