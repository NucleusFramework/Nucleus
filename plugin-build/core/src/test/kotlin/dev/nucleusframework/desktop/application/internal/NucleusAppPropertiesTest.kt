package dev.nucleusframework.desktop.application.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Properties
import java.util.jar.JarFile

class NucleusAppPropertiesTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `writes properties file and deterministic metadata jar`() {
        val outDir = tempFolder.newFolder("app-props")
        val spec =
            NucleusAppPropertiesSpec(
                appId = "com.example.demo",
                appVersion = "1.2.3",
                appVendor = "Acme",
                appDescription = "Demo app",
                appName = "Demo",
                appAumid = "com.example.aumid",
                startupWmClass = "DemoClass",
                linuxDesktopEntryId = "demo",
                startupTaskId = "SlackStartup",
                windowsWidgetsClsid = "{1234}",
                idleGc = true,
                partialRedraw = true,
                mallocArenas = false,
            )

        val propFile = NucleusAppPropertiesWriter.writeToDir(spec, outDir)
        val jarFile = NucleusAppPropertiesWriter.writeToDirAndJar(spec, outDir)

        val directProps = Properties().apply { propFile.inputStream().use(::load) }
        assertEquals("com.example.demo", directProps["app.id"])
        assertEquals("com.example.aumid", directProps["app.aumid"])
        assertEquals("true", directProps[NUCLEUS_IDLE_GC_RESOURCE_KEY])
        assertEquals("true", directProps[NUCLEUS_PARTIAL_REDRAW_RESOURCE_KEY])
        assertNull(directProps[NUCLEUS_MALLOC_ARENA_MAX_RESOURCE_KEY])

        JarFile(jarFile).use { jf ->
            val entry = jf.getJarEntry(NucleusAppPropertiesWriter.RESOURCE_ENTRY)
            assertNotNull(entry)
            val jarProps = Properties().apply { jf.getInputStream(entry).use(::load) }
            assertEquals("1.2.3", jarProps["app.version"])
            assertEquals("{1234}", jarProps["windows.widgets.clsid"])
        }
    }
}
