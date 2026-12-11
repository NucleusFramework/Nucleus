package dev.nucleusframework.packaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AotCacheStepTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `validateJdkVersion rejects JDK older than 25`() {
        val dummyDir = tempFolder.newFolder("jdk21")
        val req = AotCacheRequest(appDir = dummyDir, javaHome = dummyDir, jdkMajorVersion = 21)
        val err =
            runCatching {
                AotCacheStep.validateJdkVersion(req, adapterCaching = false, PackagingServices())
            }.exceptionOrNull()
        assertTrue(err is IllegalStateException)
        assertTrue(err?.message?.contains("25") == true)
    }

    @Test
    fun `validateJdkVersion warns when adapter caching is enabled on JDK 25`() {
        val dummyDir = tempFolder.newFolder("jdk25")
        val warnings = mutableListOf<String>()
        val logger =
            object : NucleusLogger {
                override fun debug(message: String) = Unit

                override fun info(message: String) = Unit

                override fun lifecycle(message: String) = Unit

                override fun warn(message: String) {
                    warnings += message
                }

                override fun error(message: String) = Unit
            }
        val req = AotCacheRequest(appDir = dummyDir, javaHome = dummyDir, jdkMajorVersion = 25)
        AotCacheStep.validateJdkVersion(req, adapterCaching = true, PackagingServices(logger = logger))
        assertEquals(1, warnings.size)
        assertTrue(warnings.single().contains("CPU features"))
    }

    @Test
    fun `resolveAppDir accepts either direct app bundle or parent distributable root`() {
        val root = tempFolder.newFolder("dist")
        val appDir = root.resolve("MyApp").apply { mkdirs() }
        appDir.resolve("lib/app").mkdirs()

        assertEquals(appDir, AotCacheStep.resolveAppDir(appDir))
        assertEquals(appDir, AotCacheStep.resolveAppDir(root))
    }
}
