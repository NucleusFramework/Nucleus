package dev.nucleusframework.desktop.application.internal.transforms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode
import java.io.File
import java.util.jar.JarFile

/** Regression canary for [NoJavaDesktopPatcher], run against the real artifacts the consumers resolve. */
class NoJavaDesktopTransformTest {
    @Test
    fun `compose resources read the system environment without AWT`() {
        val jar = jars.single { it.name.startsWith("library-desktop-") }
        val original =
            JarFile(jar).use { file ->
                file.getInputStream(file.getEntry("$RESOURCE_ENVIRONMENT.class")).use { it.readBytes() }
            }
        assertTrue("Compose no longer asks AWT: drop rule 18", awtCallsOf(original).isNotEmpty())

        val patched = checkNotNull(NoJavaDesktopPatcher.patchClass(original, mutableListOf()))

        assertEquals(emptyList<String>(), awtCallsOf(patched))
    }

    @Test
    fun `no class of Jewel's menus names Swing's KeyStroke`() {
        val named = mutableListOf<String>()
        for (jar in jars.filter { it.name.startsWith("jewel-") }) {
            JarFile(jar).use { file ->
                for (entry in file.entries().asSequence().filter { it.name.endsWith(".class") }) {
                    val bytes = file.getInputStream(entry).use { it.readBytes() }
                    if (!namesKeyStroke(bytes)) continue
                    val patched = checkNotNull(NoJavaDesktopPatcher.patchClass(bytes, mutableListOf()))
                    named += entry.name
                    assertFalse(entry.name, namesKeyStroke(patched))
                }
            }
        }
        assertTrue("Jewel no longer uses KeyStroke: drop rule 8", named.isNotEmpty())
    }

    /** Kotlin's `@Metadata` apart: its strings name the type too, and load nothing. */
    private fun namesKeyStroke(bytes: ByteArray): Boolean {
        val node = ClassNode()
        ClassReader(bytes).accept(node, 0)
        node.visibleAnnotations = null
        val code = ClassWriter(0).also(node::accept).toByteArray()
        return "javax/swing/KeyStroke" in String(code, Charsets.ISO_8859_1)
    }

    private fun awtCallsOf(bytes: ByteArray): List<String> {
        val node = ClassNode()
        ClassReader(bytes).accept(node, 0)
        return node.methods
            .flatMap { it.instructions }
            .filterIsInstance<MethodInsnNode>()
            .filter { it.owner.startsWith("java/awt/") }
            .map { "${it.owner}.${it.name}" }
    }

    private companion object {
        const val RESOURCE_ENVIRONMENT = "org/jetbrains/compose/resources/ResourceEnvironment_desktopKt"

        val jars: List<File> by lazy {
            checkNotNull(System.getProperty("test.nojavadesktop.jars")) {
                "test.nojavadesktop.jars system property not set (see test-analysis-libraries.gradle.kts)"
            }.split(File.pathSeparator).filter { it.isNotBlank() }.map(::File)
        }
    }
}
