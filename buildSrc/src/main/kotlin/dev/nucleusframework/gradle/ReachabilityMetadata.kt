package dev.nucleusframework.gradle

import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import java.io.File

/**
 * Writes `META-INF/native-image/<metadataPath>/reachability-metadata.json` from the
 * `@NativeImageAccess` annotations found in [classes], merged into the optional hand-written
 * [baseMetadata] (resources, proxies, or types the module does not own).
 */
abstract class GenerateReachabilityMetadataTask : DefaultTask() {
    @get:Classpath
    abstract val classes: ConfigurableFileCollection

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val baseMetadata: RegularFileProperty

    /** `<group>/<artifact>`, the directory native-image expects under `META-INF/native-image/`. */
    @get:Input
    abstract val metadataPath: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /** Scans the compiled classes and rewrites the metadata file. */
    @TaskAction
    fun generate() {
        val scanned =
            classes.asFileTree.files
                .filter { it.name.endsWith(".class") }
                .sortedBy { it.invariantSeparatorsPath }
                // Kotlin copies annotations onto the static bridges of an interface's default
                // methods (`$DefaultImpls`), which native code never sees.
                .filterNot { it.name.endsWith("\$DefaultImpls.class") }
                .mapNotNull { scanClass(it) }
                .sortedBy { it.type }

        @Suppress("UNCHECKED_CAST")
        val base =
            baseMetadata.orNull
                ?.asFile
                ?.let { JsonSlurper().parse(it) as Map<String, Any?> }
                .orEmpty()
        val merged = mergeInto(base, scanned)

        val root = outputDir.get().asFile
        root.deleteRecursively()
        if (merged.isEmpty()) return
        File(root, "META-INF/native-image/${metadataPath.get()}/reachability-metadata.json").apply {
            parentFile.mkdirs()
            writeText(toJson(merged) + "\n")
        }
    }
}

/** One type to register, built from the annotations of a single class file. */
internal data class TypeEntry(
    val type: String,
    var jni: Boolean = false,
    val declared: MutableSet<String> = sortedSetOf(),
    val methods: MutableList<Pair<String, List<String>>> = mutableListOf(),
    val fields: MutableList<String> = mutableListOf(),
)

private const val ANNOTATION_DESCRIPTOR = "Ldev/nucleusframework/graalvm/annotations/NativeImageAccess;"

/** Returns the registrations a class file asks for, or `null` when it carries no annotation. */
internal fun scanClass(file: File): TypeEntry? {
    var entry: TypeEntry? = null

    // Reads `jni` and `members` off one annotation occurrence and hands them to [onFound].
    fun annotationVisitor(onFound: (jni: Boolean, members: Set<String>) -> Unit): AnnotationVisitor {
        var jni = false
        val members = mutableSetOf<String>()
        return object : AnnotationVisitor(Opcodes.ASM9) {
            override fun visit(
                name: String?,
                value: Any?,
            ) {
                if (name == "jni") jni = value == true
            }

            override fun visitArray(name: String?): AnnotationVisitor? =
                if (name != "members") {
                    null
                } else {
                    object : AnnotationVisitor(Opcodes.ASM9) {
                        override fun visitEnum(
                            name: String?,
                            descriptor: String?,
                            value: String,
                        ) {
                            members += MEMBER_KEYS.getValue(value)
                        }
                    }
                }

            override fun visitEnd() = onFound(jni, members)
        }
    }

    ClassReader(file.readBytes()).accept(
        object : ClassVisitor(Opcodes.ASM9) {
            private lateinit var type: String

            private fun entry(): TypeEntry = entry ?: TypeEntry(type).also { entry = it }

            override fun visit(
                version: Int,
                access: Int,
                name: String,
                signature: String?,
                superName: String?,
                interfaces: Array<out String>?,
            ) {
                type = Type.getObjectType(name).className
            }

            override fun visitAnnotation(
                descriptor: String,
                visible: Boolean,
            ): AnnotationVisitor? =
                if (descriptor != ANNOTATION_DESCRIPTOR) {
                    null
                } else {
                    annotationVisitor { jni, members ->
                        entry().declared += members
                        entry().jni = entry().jni || jni
                    }
                }

            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor =
                object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitAnnotation(
                        annotationDescriptor: String,
                        visible: Boolean,
                    ): AnnotationVisitor? =
                        if (annotationDescriptor != ANNOTATION_DESCRIPTOR) {
                            null
                        } else {
                            annotationVisitor { jni, _ ->
                                entry().jni = entry().jni || jni
                                entry().methods += name to Type.getArgumentTypes(descriptor).map { it.className }
                            }
                        }
                }

            override fun visitField(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                value: Any?,
            ): FieldVisitor =
                object : FieldVisitor(Opcodes.ASM9) {
                    override fun visitAnnotation(
                        annotationDescriptor: String,
                        visible: Boolean,
                    ): AnnotationVisitor? =
                        if (annotationDescriptor != ANNOTATION_DESCRIPTOR) {
                            null
                        } else {
                            annotationVisitor { jni, _ ->
                                entry().jni = entry().jni || jni
                                entry().fields += name
                            }
                        }
                }
        },
        ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
    )
    return entry
}

/**
 * Adds [scanned] to the `reflection` section of [base]. A type already listed there gets the
 * union of both registrations; the other sections of [base] are kept as they are.
 */
@Suppress("UNCHECKED_CAST")
internal fun mergeInto(
    base: Map<String, Any?>,
    scanned: List<TypeEntry>,
): Map<String, Any?> {
    val reflection =
        (base["reflection"] as List<Map<String, Any?>>? ?: emptyList())
            .map { LinkedHashMap(it) }
            .toMutableList()
    for (entry in scanned) {
        val existing = reflection.find { it["type"] == entry.type }
        if (existing == null) {
            reflection += entry.toJsonMap()
            continue
        }
        if (entry.jni) existing["jniAccessible"] = true
        entry.declared.forEach { existing[it] = true }
        val methods = (existing["methods"] as List<Map<String, Any?>>? ?: emptyList()).toMutableList()
        entry.methods.map { it.toJsonMap() }.filter { it !in methods }.forEach { methods += it }
        if (methods.isNotEmpty()) existing["methods"] = methods
        val fields = (existing["fields"] as List<Map<String, Any?>>? ?: emptyList()).toMutableList()
        entry.fields.map { mapOf("name" to it) }.filter { it !in fields }.forEach { fields += it }
        if (fields.isNotEmpty()) existing["fields"] = fields
    }
    if (reflection.isEmpty()) return base
    return LinkedHashMap(base).apply { this["reflection"] = reflection }
}

private val MEMBER_KEYS =
    mapOf(
        "CONSTRUCTORS" to "allDeclaredConstructors",
        "METHODS" to "allDeclaredMethods",
        "FIELDS" to "allDeclaredFields",
    )

private fun Pair<String, List<String>>.toJsonMap(): Map<String, Any?> = mapOf("name" to first, "parameterTypes" to second)

private fun TypeEntry.toJsonMap(): LinkedHashMap<String, Any?> =
    linkedMapOf<String, Any?>("type" to type).apply {
        if (jni) this["jniAccessible"] = true
        MEMBER_KEYS.values.filter { it in declared }.forEach { this[it] = true }
        if (methods.isNotEmpty()) this["methods"] = methods.map { it.toJsonMap() }
        if (fields.isNotEmpty()) this["fields"] = fields.map { mapOf("name" to it) }
    }

/** Two-space JSON, the layout of the hand-written files, so diffs against them stay readable. */
internal fun toJson(
    value: Any?,
    indent: String = "",
): String {
    val inner = "$indent  "
    return when (value) {
        null -> "null"
        is String -> "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        is Number, is Boolean -> value.toString()
        is Map<*, *> ->
            if (value.isEmpty()) {
                "{}"
            } else {
                value.entries.joinToString(",\n", "{\n", "\n$indent}") { (k, v) ->
                    "$inner${toJson(k.toString())}: ${toJson(v, inner)}"
                }
            }
        is List<*> ->
            if (value.isEmpty()) {
                "[]"
            } else {
                value.joinToString(",\n", "[\n", "\n$indent]") { "$inner${toJson(it, inner)}" }
            }
        else -> throw GradleException("Unsupported JSON value: $value (${value::class})")
    }
}
