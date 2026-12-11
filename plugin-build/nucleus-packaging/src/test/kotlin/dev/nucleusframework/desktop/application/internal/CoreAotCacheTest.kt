package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.NoopNucleusLogger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CoreAotCacheTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `parses and injects AOT cache into jpackage cfg`() {
        val dir = tempFolder.newFolder("app")
        val cfg = dir.resolve("Demo.cfg")
        cfg.writeText(
            """
            [Application]
            app.classpath=${'$'}APPDIR/demo.jar
            app.classpath=${'$'}APPDIR/lib.jar
            app.mainclass=com.example.MainKt

            [JavaOptions]
            java-options=-Xmx256m
            java-options=-XX:AOTCache=${'$'}APPDIR/old.aot
            """.trimIndent(),
        )

        val parsed = CoreAotCache.parseCfgFile(cfg, dir)
        assertEquals("com.example.MainKt", parsed.mainClass)
        assertEquals(listOf("-Xmx256m"), parsed.javaOptions)
        assertTrue(parsed.classpath.contains(dir.resolve("demo.jar").absolutePath))
        assertTrue(parsed.classpath.contains(dir.resolve("lib.jar").absolutePath))

        val cleanedCfg = dir.resolve("Clean.cfg")
        cleanedCfg.writeText("[Application]\napp.mainclass=com.example.MainKt\n\n[JavaOptions]\njava-options=-Xmx256m\n")
        val adapterArgs = CoreAotCache.buildAotAdapterCachingArgs(adapterCaching = false)
        CoreAotCache.injectAotCacheIntoCfg(cleanedCfg, adapterArgs, NoopNucleusLogger)
        val updated = cleanedCfg.readText()
        assertTrue(updated.contains("java-options=-XX:-AOTAdapterCaching"))
        assertTrue(updated.contains("java-options=-XX:AOTCache=${'$'}APPDIR/${CoreAotCache.AOT_CACHE_FILENAME}"))

        val javaArgs =
            CoreAotCache.buildAotJavaArgs(
                classpath = parsed.classpath,
                javaOptions = parsed.javaOptions,
                mainClass = parsed.mainClass,
                aotCacheFile = dir.resolve(CoreAotCache.AOT_CACHE_FILENAME),
                tuningArgs = adapterArgs,
            )
        assertTrue(javaArgs.any { it.startsWith("-XX:AOTCacheOutput=") })
        assertTrue(javaArgs.contains("-XX:-AOTAdapterCaching"))
        assertFalse(javaArgs.isEmpty())
    }
}
