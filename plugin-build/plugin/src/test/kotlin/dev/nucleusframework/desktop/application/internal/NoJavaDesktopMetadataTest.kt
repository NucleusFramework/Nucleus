package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.tasks.isJavaDesktopClassName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NoJavaDesktopMetadataTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `the macOS packages of java desktop are recognized`() {
        listOf("sun.lwawt.macosx.LWCToolkit", "com.apple.laf.AquaLookAndFeel", "com.apple.eawt.FullScreenHandler")
            .forEach { assertTrue(it, isJavaDesktopClassName(it)) }
        assertFalse(isJavaDesktopClassName("java.awt.datatransfer.DataFlavor"))
    }

    @Test
    fun `the packages of the modules removed with java desktop are recognized`() {
        listOf("com.sun.java.accessibility.internal.AccessBridge", "jdk.swing.interop.SwingInterOpUtils")
            .forEach { assertTrue(it, isJavaDesktopClassName(it)) }
    }

    @Test
    fun `platform metadata registers no java desktop type without java desktop`() {
        listOf("macos", "windows", "linux").forEach { platform ->
            val dir = tmp.newFolder(platform)
            writePlatformMetadata(platform, dir, mainClass = "app.MainKt", noJavaDesktop = true)
            val types =
                Regex("\"type\": \"([^\"]+)\"")
                    .findAll(dir.resolve("reachability-metadata.json").readText())
                    .map { it.groupValues[1] }
                    .toList()
            assertTrue(platform, "app.MainKt" in types)
            assertEquals(platform, emptyList<String>(), types.filter(::isJavaDesktopClassName))
        }
    }
}
