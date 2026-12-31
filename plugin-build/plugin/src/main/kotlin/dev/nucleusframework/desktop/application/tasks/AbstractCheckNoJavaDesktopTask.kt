// Prototype (docs/internals/no-java-desktop.md).
@file:Suppress("LoopWithTooManyJumpStatements", "MaxLineLength")

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.TypeInsnNode
import java.io.File
import java.util.jar.JarFile

/**
 * `nucleusOptimization { noJavaDesktop }` (prototype): scans the app's runtime jars (after the
 * plugin's bytecode patches) for references to `java.desktop` (AWT, Swing, Java2D, ImageIO,
 * `java.beans`, ...) and writes a report. Nothing fails the build: a reference only breaks when the
 * code runs, except for the two kinds listed first, which break a class as soon as it is loaded:
 *
 * - **link time**: a class that extends or implements a `java.desktop` type, or catches one (the
 *   verifier loads every catch type when it links the class);
 * - **init time**: a static initialiser that touches a `java.desktop` type.
 *
 * Every other reference is counted per jar ("run time": breaks only if executed).
 */
@DisableCachingByDefault(because = "A report for the prototype, cheap to recompute")
abstract class AbstractCheckNoJavaDesktopTask : AbstractNucleusTask() {
    /** The app's runtime jars. */
    @get:InputFiles
    @get:Classpath
    val files: ConfigurableFileCollection = objects.fileCollection()

    /** The report, one section per kind. */
    @get:OutputFile
    val report: RegularFileProperty = objects.fileProperty()

    /** Scans [files] and writes [report]. */
    @TaskAction
    fun run() {
        val linkTime = sortedSetOf<String>()
        val initTime = sortedSetOf<String>()
        val runTime = sortedMapOf<String, Int>()
        val referenced = sortedMapOf<String, Int>()
        for (file in files.files.filter { it.isFile && it.name.endsWith(".jar") }) {
            scanJar(file) { cls, kind, types ->
                when (kind) {
                    Kind.LINK -> linkTime += "${file.name}: $cls -> ${types.joinToString()}"
                    Kind.INIT -> initTime += "${file.name}: $cls -> ${types.joinToString()}"
                    Kind.RUN -> runTime.merge(file.name, 1, Int::plus)
                }
                for (type in types) referenced.merge(type, 1, Int::plus)
            }
        }
        val out = report.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            buildString {
                appendLine("# java.desktop references in the runtime classpath (noJavaDesktop prototype)")
                appendLine()
                appendLine("## Link time: the class itself fails to load (${linkTime.size})")
                linkTime.forEach { appendLine(it) }
                appendLine()
                appendLine("## Init time: <clinit> touches java.desktop (${initTime.size})")
                initTime.forEach { appendLine(it) }
                appendLine()
                appendLine("## Run time: classes per jar with other references (fail only when executed)")
                runTime.forEach { (jar, count) -> appendLine("$jar: $count") }
                appendLine()
                appendLine("## Most referenced java.desktop types")
                referenced.entries.sortedByDescending { it.value }.take(TOP_TYPES).forEach { appendLine("${it.value}\t${it.key}") }
            },
        )
        logger.warn(
            "Nucleus noJavaDesktop: {} classes fail at link time and {} at class init without java.desktop, " +
                "{} more reference it at run time. Report: {}",
            linkTime.size,
            initTime.size,
            runTime.values.sum(),
            out,
        )
    }

    private enum class Kind { LINK, INIT, RUN }

    private fun scanJar(
        file: File,
        onClass: (String, Kind, Set<String>) -> Unit,
    ) {
        JarFile(file).use { jar ->
            for (entry in jar.entries()) {
                if (!entry.name.endsWith(".class") || entry.name.startsWith("META-INF/versions/")) continue
                val bytes = jar.getInputStream(entry).use { it.readBytes() }
                val node = ClassNode()
                ClassReader(bytes).accept(node, ClassReader.SKIP_FRAMES or ClassReader.SKIP_DEBUG)
                val name = node.name.replace('/', '.')
                val supers = (listOfNotNull(node.superName) + node.interfaces).filter(::isJavaDesktop).toSet()
                val catches = node.methods.flatMap { m -> m.tryCatchBlocks.mapNotNull { it.type } }.filter(::isJavaDesktop).toSet()
                if (supers.isNotEmpty() || catches.isNotEmpty()) {
                    onClass(name, Kind.LINK, supers + catches)
                    continue
                }
                val clinit = node.methods.firstOrNull { it.name == "<clinit>" }?.let(::referencedTypes).orEmpty()
                if (clinit.isNotEmpty()) {
                    onClass(name, Kind.INIT, clinit)
                    continue
                }
                val all =
                    node.methods.flatMapTo(mutableSetOf()) { referencedTypes(it) + descriptorTypes(it.desc) } +
                        node.fields.flatMap { descriptorTypes(it.desc) }
                if (all.isNotEmpty()) onClass(name, Kind.RUN, all)
            }
        }
    }

    private fun referencedTypes(method: org.objectweb.asm.tree.MethodNode): Set<String> =
        method.instructions.flatMapTo(mutableSetOf()) { insn ->
            when (insn) {
                is MethodInsnNode -> listOf(insn.owner) + descriptorTypes(insn.desc)
                is FieldInsnNode -> listOf(insn.owner) + descriptorTypes(insn.desc)
                is TypeInsnNode -> listOf(Type.getObjectType(insn.desc).let { if (it.sort == Type.ARRAY) it.elementType else it }.internalName)
                else -> emptyList()
            }.filter(::isJavaDesktop)
        }

    private fun descriptorTypes(desc: String): List<String> {
        val types =
            if (desc.startsWith("(")) {
                Type.getArgumentTypes(desc).toList() + Type.getReturnType(desc)
            } else {
                listOf(Type.getType(desc))
            }
        return types.mapNotNull { t ->
            val e = if (t.sort == Type.ARRAY) t.elementType else t
            e.takeIf { it.sort == Type.OBJECT }?.internalName
        }.filter(::isJavaDesktop)
    }

    internal companion object {
        const val TOP_TYPES = 40

        // java.desktop's packages (java.awt.datatransfer is java.datatransfer, which stays), and those
        // of the modules that go with it (NO_JAVA_DESKTOP_REMOVED_MODULES).
        val PREFIXES =
            listOf(
                "java/awt/", "javax/swing/", "javax/imageio/", "javax/print/", "javax/sound/",
                "javax/accessibility/", "java/beans/", "java/applet/", "sun/awt/", "sun/java2d/",
                "sun/font/", "sun/swing/", "sun/print/", "com/sun/java/swing/", "com/sun/beans/",
                "com/sun/imageio/", "com/sun/media/sound/", "com/sun/accessibility/",
                // macOS: LWCToolkit and its peers, Aqua, the Apple extensions.
                "sun/lwawt/", "apple/laf/", "com/apple/laf/", "com/apple/eawt/", "com/apple/eio/",
                // jdk.accessibility (Windows: the Java Access Bridge) and jdk.unsupported.desktop.
                "com/sun/java/accessibility/", "jdk/swing/interop/",
            )

        fun isJavaDesktop(type: String): Boolean =
            !type.startsWith("java/awt/datatransfer/") && PREFIXES.any { type.startsWith(it) }
    }
}

/** Whether [className] (dotted or internal form) belongs to `java.desktop` or a module removed with it. */
internal fun isJavaDesktopClassName(className: String): Boolean =
    AbstractCheckNoJavaDesktopTask.isJavaDesktop(className.replace('.', '/'))

/**
 * Drops the entries of a reachability-metadata root whose `type` is a `java.desktop` class
 * (`nucleusOptimization { noJavaDesktop }`): registered, they keep AWT reachable in a native image.
 */
@Suppress("UNCHECKED_CAST")
internal fun withoutJavaDesktopTypes(root: Map<String, Any?>): Map<String, Any?> =
    root.mapValues { (_, value) ->
        if (value is List<*>) {
            value.filterNot { entry ->
                val type = (entry as? Map<String, Any?>)?.get("type")
                type is String && isJavaDesktopClassName(type)
            }
        } else {
            value
        }
    }
