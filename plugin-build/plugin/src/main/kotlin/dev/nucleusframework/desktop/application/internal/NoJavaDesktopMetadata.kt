// Prototype (docs/internals/no-java-desktop.md).
@file:Suppress("MaxLineLength", "MatchingDeclarationName", "LoopWithTooManyJumpStatements")

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.internal.analyzer.JniEntry
import dev.nucleusframework.desktop.application.internal.analyzer.MethodSignature
import dev.nucleusframework.desktop.application.internal.analyzer.ReflectionEntry
import dev.nucleusframework.desktop.application.tasks.isJavaDesktopClassName
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode
import java.io.File
import java.util.zip.ZipFile

/**
 * Tells which classes of a classpath cannot exist without `java.desktop`: a `java.desktop` class,
 * or one whose superclass, interfaces, fields or method signatures name such a class
 * (transitively, e.g. Skiko's `AwtRenderer` takes a `SkiaLayer`, a `JPanel`). Registering one for
 * reflection or JNI would keep AWT in a native image built for `nucleusOptimization { noJavaDesktop }`.
 */
internal class JavaDesktopTaint(
    classpath: Collection<File>,
) : AutoCloseable {
    private val zips = mutableListOf<ZipFile>()
    private val index = HashMap<String, () -> ByteArray>()
    private val cache = HashMap<String, Boolean>()

    init {
        for (file in classpath) {
            when {
                file.isFile && file.name.endsWith(".jar") -> {
                    val zip = ZipFile(file).also(zips::add)
                    for (entry in zip.entries()) {
                        val name = entry.name
                        if (name.endsWith(".class") && !name.startsWith("META-INF/")) {
                            index.putLazily(name.removeSuffix(".class")) { zip.getInputStream(entry).use { it.readBytes() } }
                        }
                    }
                }
                file.isDirectory ->
                    file.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }.forEach { f ->
                        index.putLazily(f.relativeTo(file).invariantSeparatorsPath.removeSuffix(".class")) { f.readBytes() }
                    }
            }
        }
    }

    /** [className] in dotted or internal form. */
    fun isTainted(className: String): Boolean = tainted(className.replace('.', '/'))

    private fun tainted(name: String): Boolean {
        if (isJavaDesktopClassName(name)) return true
        cache[name]?.let { return it }
        cache[name] = false // cycles: assume clean while visiting
        val bytes = index[name]?.invoke() ?: return false
        val node = ClassNode()
        ClassReader(bytes).accept(node, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        val refs =
            sequence {
                node.superName?.let { yield(it) }
                yieldAll(node.interfaces)
                node.fields.forEach { yieldAll(descriptorClasses(it.desc)) }
                node.methods.forEach { yieldAll(descriptorClasses(it.desc)) }
            }
        val result = refs.any { it != name && tainted(it) }
        cache[name] = result
        return result
    }

    /**
     * Whether [className] only makes sense with `java.desktop`, so registering it for reflection or
     * JNI can only keep AWT reachable: a `java.desktop` class; a class that extends or implements
     * one, directly or not, which cannot even load without the module; a class nested in such a
     * class (Skiko's `HardwareLayer.Companion`: its hub names `HardwareLayer`, a `Canvas`, as its
     * declaring class); or an AWT wrapper, whose instance fields or constructors take a
     * `java.desktop` type (Compose's `AwtCursor`). Member filtering is not enough for those: a type in
     * the `reflection` section makes every member queryable, field types included.
     */
    fun isAwtBound(className: String): Boolean {
        val name = className.replace('.', '/')
        if (isJavaDesktopClassName(name) || extendsJavaDesktop(name)) return true
        if ('$' in name && extendsJavaDesktop(name.substringBeforeLast('$'))) return true
        val node = readNode(name) ?: return false
        return node.fields.any { f ->
            f.access and org.objectweb.asm.Opcodes.ACC_STATIC == 0 && descriptorClasses(f.desc).any(::isJavaDesktopClassName)
        } ||
            node.methods.any { m -> m.name == "<init>" && descriptorClasses(m.desc).any(::isJavaDesktopClassName) }
    }

    private val extendsCache = HashMap<String, Boolean>()

    private fun extendsJavaDesktop(name: String): Boolean {
        if (isJavaDesktopClassName(name)) return true
        extendsCache[name]?.let { return it }
        extendsCache[name] = false
        val node = readNode(name) ?: return false
        val result = (listOfNotNull(node.superName) + node.interfaces).any(::extendsJavaDesktop)
        extendsCache[name] = result
        return result
    }

    private fun readNode(name: String): ClassNode? {
        val bytes = index[name]?.invoke() ?: return null
        return ClassNode().also { ClassReader(bytes).accept(it, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES) }
    }

    /**
     * Whether the non-native method [name] of [className] (any overload) has code that names a
     * `java.desktop` class. The static analysis registers every method of a class with natives for
     * JNI; native code never calls such a method back, and registered it roots AWT in the image.
     */
    fun codeTouchesJavaDesktop(
        className: String,
        name: String,
    ): Boolean {
        val bytes = index[className.replace('.', '/')]?.invoke() ?: return false
        val node = ClassNode()
        ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        return node.methods.any { m ->
            m.name == name && m.access and org.objectweb.asm.Opcodes.ACC_NATIVE == 0 &&
                m.instructions.any { insn ->
                    val owner =
                        when (insn) {
                            is org.objectweb.asm.tree.MethodInsnNode -> insn.owner
                            is org.objectweb.asm.tree.FieldInsnNode -> insn.owner
                            is org.objectweb.asm.tree.TypeInsnNode -> insn.desc
                            else -> null
                        }
                    owner != null && isJavaDesktopClassName(owner)
                }
        }
    }

    /**
     * The declared methods (`<init>` included when [constructors]) of [className] whose signature
     * names no tainted class, as metadata entries; null when the class is not on the classpath or
     * none of its methods is tainted (the `allDeclared*` flag can then stay).
     */
    fun cleanDeclaredMethods(
        className: String,
        constructors: Boolean,
        publicOnly: Boolean,
    ): List<Map<String, Any?>>? {
        val bytes = index[className.replace('.', '/')]?.invoke() ?: return null
        val node = ClassNode()
        ClassReader(bytes).accept(node, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        val methods =
            node.methods.filter { m ->
                (m.name == "<init>") == constructors && m.name != "<clinit>" &&
                    (!publicOnly || m.access and org.objectweb.asm.Opcodes.ACC_PUBLIC != 0)
            }
        val clean = methods.filterNot { m -> descriptorClasses(m.desc).any(::tainted) }
        if (clean.size == methods.size) return null
        return clean.map { m ->
            mapOf("name" to m.name, "parameterTypes" to Type.getArgumentTypes(m.desc).map { it.className })
        }
    }

    /** Like [cleanDeclaredMethods], for fields. */
    fun cleanDeclaredFields(
        className: String,
        publicOnly: Boolean,
    ): List<Map<String, Any?>>? {
        val bytes = index[className.replace('.', '/')]?.invoke() ?: return null
        val node = ClassNode()
        ClassReader(bytes).accept(node, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        val fields = node.fields.filter { !publicOnly || it.access and org.objectweb.asm.Opcodes.ACC_PUBLIC != 0 }
        val clean = fields.filterNot { f -> descriptorClasses(f.desc).any(::tainted) }
        if (clean.size == fields.size) return null
        return clean.map { mapOf("name" to it.name) }
    }

    override fun close() {
        zips.forEach(ZipFile::close)
    }

    private companion object {
        /** First classpath entry wins, as on the class path. */
        fun HashMap<String, () -> ByteArray>.putLazily(
            name: String,
            bytes: () -> ByteArray,
        ) {
            if (name !in this) this[name] = bytes
        }

        fun descriptorClasses(desc: String): List<String> {
            val types = if (desc.startsWith("(")) Type.getArgumentTypes(desc).toList() + Type.getReturnType(desc) else listOf(Type.getType(desc))
            return types.mapNotNull { t -> (if (t.sort == Type.ARRAY) t.elementType else t).takeIf { it.sort == Type.OBJECT }?.internalName }
        }
    }
}

/**
 * Drops `java.desktop` types, and from the others the methods whose parameters name a tainted
 * class or whose code (non-native) names a `java.desktop` one.
 */
internal fun JavaDesktopTaint.filterJni(entries: Set<JniEntry>): Set<JniEntry> =
    entries
        .filterNot { isAwtBound(it.type) }
        .map { entry ->
            entry.copy(
                methods = entry.methods.filterNot { taintsMethod(it) || codeTouchesJavaDesktop(entry.type, it.name) }.toSet(),
            )
        }
        .toSet()

/** Drops `java.desktop` types, and from the others the methods whose parameters name a tainted class. */
internal fun JavaDesktopTaint.filterReflection(entries: Set<ReflectionEntry>): Set<ReflectionEntry> =
    entries
        .filterNot { isAwtBound(it.type) }
        .map { entry -> entry.copy(methods = entry.methods.filterNot(::taintsMethod).toSet()) }
        .toSet()

private fun JavaDesktopTaint.taintsMethod(method: MethodSignature): Boolean = method.parameterTypes.any { isTainted(it.substringBefore('[')) }

/**
 * Library JARs ship their own `META-INF/native-image` metadata (window-runtime registers
 * `java.awt.dnd.*` for its AWT drag-and-drop path), which native-image reads from the classpath.
 * Writes a copy of every such file that names a tainted type, without those entries, under
 * [outDir], and returns the `native-image` arguments that read the copies instead of the originals.
 */
internal fun JavaDesktopTaint.rewriteEmbeddedMetadata(
    jars: List<File>,
    outDir: File,
): List<String> {
    val args = mutableListOf<String>()
    var count = 0
    for (jar in jars.filter { it.isFile && it.name.endsWith(".jar") }) {
        ZipFile(jar).use { zip ->
            for (entry in zip.entries()) {
                val name = entry.name
                if (!name.startsWith("META-INF/native-image/") || !name.endsWith(".json")) continue
                val text = zip.getInputStream(entry).use { it.readBytes().decodeToString() }
                val parsed = groovy.json.JsonSlurper().parseText(text)
                val filtered = filterMetadataJson(parsed)
                if (filtered == parsed) continue
                val dir = File(outDir, "${count++}").apply { mkdirs() }
                File(dir, name.substringAfterLast('/')).writeText(groovy.json.JsonOutput.toJson(filtered))
                args += listOf("--exclude-config", Regex.escape(jar.absolutePath), Regex.escape(name))
                args += "-H:ConfigurationFileDirectories=${dir.absolutePath}"
            }
        }
    }
    return args
}


@Suppress("UNCHECKED_CAST")
private fun JavaDesktopTaint.filterMetadataJson(node: Any?): Any? =
    when (node) {
        is List<*> ->
            node
                .filterNot { (it as? Map<String, Any?>)?.let { e -> taintsEntry(e) } == true }
                .map { (it as? Map<String, Any?>)?.let(::expandAllDeclared) ?: it }
                .map(::filterMetadataJson)
        is Map<*, *> ->
            node.mapValues { (key, value) ->
                if (key == "methods" && value is List<*>) {
                    value.filterNot { m -> (m as? Map<String, Any?>)?.get("parameterTypes").let { p -> p is List<*> && p.any { it is String && isTainted(it.substringBefore('[')) } } }
                } else {
                    filterMetadataJson(value)
                }
            }
        else -> node
    }

/**
 * `allDeclaredMethods` on a class with one method whose signature names AWT (JNA's
 * `Native.getComponentID(Component)`) registers that method and keeps AWT reachable: list the
 * other methods explicitly instead.
 */
private fun JavaDesktopTaint.expandAllDeclared(entry: Map<String, Any?>): Map<String, Any?> {
    val type = entry["type"] as? String ?: return entry
    var result = entry
    val explicit = (entry["methods"] as? List<*>).orEmpty()
    for ((flag, constructors, publicOnly) in ALL_METHOD_FLAGS) {
        if (result[flag] != true) continue
        val clean = cleanDeclaredMethods(type, constructors, publicOnly) ?: continue
        result = result - flag + ("methods" to (explicit + clean + (result["methods"] as? List<*>).orEmpty()).distinct())
    }
    for ((flag, publicOnly) in listOf("allDeclaredFields" to false, "allPublicFields" to true)) {
        if (result[flag] != true) continue
        val clean = cleanDeclaredFields(type, publicOnly) ?: continue
        result = result - flag + ("fields" to ((result["fields"] as? List<*>).orEmpty() + clean).distinct())
    }
    return result
}

private val ALL_METHOD_FLAGS =
    listOf(
        Triple("allDeclaredMethods", false, false),
        Triple("allPublicMethods", false, true),
        Triple("allDeclaredConstructors", true, false),
        Triple("allPublicConstructors", true, true),
    )

/**
 * Only AWT-bound types ([JavaDesktopTaint.isAwtBound]) go whole; a class merely naming one keeps
 * its other members (JNA's `Native`).
 */
private fun JavaDesktopTaint.taintsEntry(entry: Map<String, Any?>): Boolean {
    val type = entry["type"] ?: entry["name"]
    return type is String && isAwtBound(type.substringBefore('['))
}

/**
 * `-H:ConfigurationFileDirectories=<dir>` -> the same option on a copy of `<dir>` without the
 * entries that name a tainted type, when one of its files names `java.desktop`; any other argument
 * unchanged.
 */
internal fun JavaDesktopTaint.rewriteConfigDirectoryArg(
    arg: String,
    outRoot: File,
): String {
    val prefix = "-H:ConfigurationFileDirectories="
    if (!arg.startsWith(prefix)) return arg
    val dir = File(arg.removePrefix(prefix))
    val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty()
    val slurper = groovy.json.JsonSlurper()
    val outputs =
        files.associateWith { file ->
            val parsed = slurper.parseText(file.readText())
            val filtered = filterMetadataJson(parsed)
            if (filtered == parsed) null else groovy.json.JsonOutput.toJson(filtered)
        }
    if (outputs.values.all { it == null }) return arg
    val copy = File(outRoot, "dirs/${outRoot.resolve("dirs").list()?.size ?: 0}").apply { mkdirs() }
    for ((file, text) in outputs) {
        File(copy, file.name).writeText(text ?: file.readText())
    }
    return prefix + copy.absolutePath
}
