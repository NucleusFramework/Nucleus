package dev.nucleusframework.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import java.io.File

/** One `external fun` of the module, as the JVM sees it. */
internal data class NativeMethod(
    /** Internal name of the declaring class, `dev/nucleusframework/foo/Bridge`. */
    val owner: String,
    val name: String,
    val descriptor: String,
    val isStatic: Boolean,
) {
    /** The JNI short name, `Java_<class>_<method>`. */
    val shortSymbol: String get() = "Java_${mangleJni(owner)}_${mangleJni(name)}"

    /** The JNI long name, needed when [owner] declares several natives named [name]. */
    val longSymbol: String get() = "${shortSymbol}__${mangleJni(descriptor.substringAfter('(').substringBefore(')'))}"
}

/** Returns every native method declared in [classes], in a stable order. */
internal fun scanNativeMethods(classes: Iterable<File>): List<NativeMethod> =
    classes
        .filter { it.name.endsWith(".class") }
        .flatMap { file ->
            val found = mutableListOf<NativeMethod>()
            ClassReader(file.readBytes()).accept(
                object : ClassVisitor(Opcodes.ASM9) {
                    private lateinit var owner: String

                    override fun visit(
                        version: Int,
                        access: Int,
                        name: String,
                        signature: String?,
                        superName: String?,
                        interfaces: Array<out String>?,
                    ) {
                        owner = name
                    }

                    override fun visitMethod(
                        access: Int,
                        name: String,
                        descriptor: String,
                        signature: String?,
                        exceptions: Array<out String>?,
                    ): MethodVisitor? {
                        if (access and Opcodes.ACC_NATIVE == 0 || access and Opcodes.ACC_SYNTHETIC != 0) return null
                        val method = NativeMethod(owner, name, descriptor, access and Opcodes.ACC_STATIC != 0)
                        found += method
                        // GraalVM's `@CFunction` natives call C directly: they are not JNI exports.
                        return object : MethodVisitor(Opcodes.ASM9) {
                            override fun visitAnnotation(
                                annotationDescriptor: String,
                                visible: Boolean,
                            ): AnnotationVisitor? {
                                if (annotationDescriptor in GRAALVM_C_CALL_ANNOTATIONS) found -= method
                                return null
                            }
                        }
                    }
                },
                ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
            )
            found
        }.sortedWith(compareBy({ it.owner }, { it.name }, { it.descriptor }))

private val GRAALVM_C_CALL_ANNOTATIONS =
    setOf(
        "Lorg/graalvm/nativeimage/c/function/CFunction;",
        "Lorg/graalvm/nativeimage/c/function/InvokeCFunctionPointer;",
    )

/** The symbol the JVM looks up for each method: the long name only for overloaded natives. */
internal fun jniSymbols(methods: List<NativeMethod>): Map<NativeMethod, String> {
    val overloaded = methods.groupingBy { it.owner to it.name }.eachCount().filterValues { it > 1 }.keys
    return methods.associateWith { if ((it.owner to it.name) in overloaded) it.longSymbol else it.shortSymbol }
}

/** Escapes a class or method name per the JNI specification's name mangling. */
internal fun mangleJni(value: String): String =
    buildString {
        for (c in value) {
            when (c) {
                '/' -> append('_')
                '_' -> append("_1")
                ';' -> append("_2")
                '[' -> append("_3")
                in 'a'..'z', in 'A'..'Z', in '0'..'9' -> append(c)
                else -> append("_0").append("%04x".format(c.code))
            }
        }
    }

/** The C type `javac -h` writes for [type]. */
private fun cType(type: Type): String =
    when (type.sort) {
        Type.VOID -> "void"
        Type.BOOLEAN -> "jboolean"
        Type.CHAR -> "jchar"
        Type.BYTE -> "jbyte"
        Type.SHORT -> "jshort"
        Type.INT -> "jint"
        Type.FLOAT -> "jfloat"
        Type.LONG -> "jlong"
        Type.DOUBLE -> "jdouble"
        Type.ARRAY ->
            if (type.dimensions == 1 && type.elementType.sort != Type.OBJECT) {
                "${cType(type.elementType)}Array"
            } else {
                "jobjectArray"
            }
        else ->
            when (type.internalName) {
                "java/lang/String" -> "jstring"
                "java/lang/Class" -> "jclass"
                "java/lang/Throwable" -> "jthrowable"
                else -> "jobject"
            }
    }

/** The module header: one `JNIEXPORT` prototype per native method, grouped by class. */
internal fun renderJniHeader(
    moduleName: String,
    methods: List<NativeMethod>,
): String {
    val guard = "NUCLEUS_${moduleName.uppercase().replace(Regex("[^A-Z0-9]"), "_")}_JNI_H"
    val symbols = jniSymbols(methods)
    return buildString {
        appendLine("/*")
        appendLine(" * Generated by `./gradlew :$moduleName:generateJniHeaders` from the module's")
        appendLine(" * `external fun` declarations. Do not edit: `checkJniHeaders` fails on any drift.")
        appendLine(" */")
        appendLine("#ifndef $guard")
        appendLine("#define $guard")
        appendLine()
        appendLine("#include <jni.h>")
        appendLine()
        appendLine("#ifdef __cplusplus")
        appendLine("extern \"C\" {")
        appendLine("#endif")
        for ((owner, ofClass) in methods.groupBy { it.owner }) {
            appendLine()
            appendLine("/* ${Type.getObjectType(owner).className} */")
            for (method in ofClass) {
                val type = Type.getMethodType(method.descriptor)
                val parameters =
                    listOf("JNIEnv *", if (method.isStatic) "jclass" else "jobject") + type.argumentTypes.map(::cType)
                appendLine()
                appendLine("/* ${method.name}${method.descriptor} */")
                appendLine("JNIEXPORT ${cType(type.returnType)} JNICALL ${symbols.getValue(method)}(${parameters.joinToString()});")
            }
        }
        appendLine()
        appendLine("#ifdef __cplusplus")
        appendLine("}")
        appendLine("#endif")
        appendLine()
        appendLine("#endif /* $guard */")
    }
}

/** File types a module's JNI exports may be defined in. */
internal val JNI_SOURCE_EXTENSIONS = setOf("c", "h", "m", "mm", "cpp", "cc", "hpp", "rs")

/** C-family sources, the ones that can include the generated header. */
internal val C_SOURCE_EXTENSIONS = JNI_SOURCE_EXTENSIONS - "rs"

/** `Java_x(` in C, `fn Java_x(` or `fn Java_x<'local>(` in Rust. */
private val DEFINED_SYMBOL = Regex("""\b(Java_[A-Za-z0-9_]+)\s*[(<]""")

private val COMMENT = Regex("""/\*[\s\S]*?\*/|//[^\n]*""")

/** A preprocessor directive, continuation lines included. */
private val DIRECTIVE = Regex("""(?m)^[ \t]*#(?:[^\n\\]|\\[\s\S])*""")

private val MACRO_DEFINITION = Regex("""^\s*#\s*define\s+(\w+)\(([^)]*)\)([\s\S]*)""")

private val TOKEN_PASTE = Regex("""\b(Java_[A-Za-z0-9_]*)\s*##\s*(\w+)""")

/**
 * A function-like macro that pastes one of its parameters onto a `Java_…` prefix, the way most
 * bridges spell their exports: `#define BRIDGE(name) Java_dev_…_Bridge_##name`.
 */
private data class ExportMacro(
    /** Each export the macro defines: the `Java_…` prefix and the parameter pasted onto it. */
    val exports: List<Pair<String, Int>>,
)

/**
 * Every `Java_…` function the native sources define, mapped to one file that defines it.
 *
 * A textual scan, not a preprocessor: it sees `Java_…(` spelled out and the token-pasting macros
 * described by [ExportMacro]. An export built any other way (nested `CONCAT` macros) is invisible
 * to it and reported as missing, so keep exports in one of those two spellings.
 *
 * Macros are scoped like the preprocessor would mostly see them: those of the file itself, over
 * those of the module's headers (every per-OS bridge may define its own `BRIDGE`).
 */
internal fun definedJniSymbols(sources: Iterable<File>): Map<String, File> {
    val texts = sources.sortedBy { it.invariantSeparatorsPath }.associateWith { COMMENT.replace(it.readText(), " ") }
    val headerMacros = texts.filterKeys { it.extension in HEADER_EXTENSIONS }.values.fold(emptyMap(), ::exportMacros)
    return buildMap {
        for ((file, text) in texts) {
            val macros = exportMacros(headerMacros, text)
            val code = DIRECTIVE.replace(text, " ")
            DEFINED_SYMBOL.findAll(code).forEach { putIfAbsent(it.groupValues[1], file) }
            if (macros.isEmpty()) continue
            Regex("""\b(${macros.keys.joinToString("|")})\s*\(""").findAll(code).forEach { use ->
                val arguments = macroArguments(code, use.range.last + 1)
                for ((prefix, index) in macros.getValue(use.groupValues[1]).exports) {
                    val argument = arguments.getOrNull(index)
                    if (argument != null && argument.matches(IDENTIFIER)) putIfAbsent(prefix + argument, file)
                }
            }
        }
    }
}

private val HEADER_EXTENSIONS = setOf("h", "hpp")

private val IDENTIFIER = Regex("\\w+")

/**
 * [inherited] plus the [ExportMacro]s [text] defines, the latter winning: a macro pasting a
 * parameter onto `Java_…`, or one handing a parameter to another export macro
 * (`#define ACCESSORS(get, set) MEMORY(get) … MEMORY(set)`).
 */
private fun exportMacros(
    inherited: Map<String, ExportMacro>,
    text: String,
): Map<String, ExportMacro> {
    val definitions =
        DIRECTIVE.findAll(text).mapNotNull { directive ->
            MACRO_DEFINITION.find(directive.value)?.destructured?.let { (name, parameters, body) ->
                Triple(name, parameters.split(',').map { it.trim() }, body)
            }
        }.toList()
    val own = mutableMapOf<String, ExportMacro>()
    for ((name, parameters, body) in definitions) {
        val exports =
            TOKEN_PASTE.findAll(body).mapNotNull { paste ->
                parameters.indexOf(paste.groupValues[2]).takeIf { it >= 0 }?.let { paste.groupValues[1] to it }
            }.toList()
        if (exports.isNotEmpty()) own[name] = ExportMacro(exports)
    }
    // Indirect macros, resolved until nothing new appears (macros may be defined in any order).
    do {
        val known = inherited + own
        val before = own.size
        for ((name, parameters, body) in definitions) {
            if (name in own || known.isEmpty()) continue
            val exports =
                Regex("""\b(${known.keys.joinToString("|")})\s*\(""").findAll(body).flatMap { use ->
                    val arguments = macroArguments(body, use.range.last + 1)
                    known.getValue(use.groupValues[1]).exports.mapNotNull { (prefix, index) ->
                        parameters.indexOf(arguments.getOrNull(index)).takeIf { it >= 0 }?.let { prefix to it }
                    }
                }.toList()
            if (exports.isNotEmpty()) own[name] = ExportMacro(exports)
        }
    } while (own.size > before)
    return inherited + own
}

/** The top-level, comma-separated arguments of the macro call whose `(` is at [open] - 1. */
private fun macroArguments(
    code: String,
    open: Int,
): List<String> {
    val arguments = mutableListOf<String>()
    var depth = 0
    var start = open
    for (i in open until code.length) {
        when (code[i]) {
            '(' -> depth++
            ')' -> if (depth-- == 0) return arguments.apply { add(code.substring(start, i).trim()) }
            ',' -> if (depth == 0) arguments.add(code.substring(start, i).trim()).also { start = i + 1 }
        }
    }
    return arguments
}

/** The [NativeMethod]s and native sources a header task works from. */
abstract class JniHeaderTask : DefaultTask() {
    @get:Classpath
    abstract val classes: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val nativeSources: ConfigurableFileCollection

    @get:Input
    abstract val moduleName: Property<String>

    /** `src/main/native/jni/nucleus_<module>_jni.h`, committed next to the sources. */
    @get:Internal
    abstract val headerFile: RegularFileProperty

    /** The natives of the module; empty for a module whose bridges are not compiled from Kotlin here. */
    internal fun methods(): List<NativeMethod> = scanNativeMethods(classes.asFileTree.files)

    /** Whether the module has C-family sources, i.e. something able to include the header. */
    internal fun hasCSources(): Boolean = nativeSources.files.any { it.extension in C_SOURCE_EXTENSIONS }
}

/** Rewrites the module's JNI header from its compiled `external fun` declarations. */
abstract class GenerateJniHeadersTask : JniHeaderTask() {
    /** Writes or deletes the header. */
    @TaskAction
    fun generate() {
        val header = headerFile.get().asFile
        val methods = methods()
        if (methods.isEmpty() || !hasCSources()) {
            header.delete()
            return
        }
        header.parentFile.mkdirs()
        header.writeText(renderJniHeader(moduleName.get(), methods))
    }
}

/**
 * Fails when the committed header is stale, when a native source defines a `Java_…` function
 * no `external fun` declares (a renamed or deleted Kotlin method), or when an `external fun`
 * is defined by no native source of the module (an `UnsatisfiedLinkError` waiting to happen).
 */
abstract class CheckJniHeadersTask : JniHeaderTask() {
    /** The committed header, tracked as an input since this task only reads it. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val committedHeader: ConfigurableFileCollection

    /** Runs every check and reports all problems at once. */
    @TaskAction
    fun check() {
        val methods = methods()
        val header = headerFile.get().asFile
        val problems = mutableListOf<String>()

        val expected = if (methods.isEmpty() || !hasCSources()) null else renderJniHeader(moduleName.get(), methods)
        val actual = header.takeIf { it.isFile }?.readText()
        if (expected != actual) {
            problems += "${header.name} is stale: run `./gradlew :${moduleName.get()}:generateJniHeaders` and commit it"
        }

        val declared = jniSymbols(methods).entries.associate { (method, symbol) -> symbol to method }
        val defined = definedJniSymbols(nativeSources.files.filter { it != header })
        for ((symbol, file) in defined) {
            if (symbol !in declared) problems += "$symbol is defined in $file but no external fun declares it"
        }
        for ((symbol, method) in declared) {
            if (symbol !in defined) {
                problems += "${Type.getObjectType(method.owner).className}.${method.name} has no native definition ($symbol)"
            }
        }

        if (problems.isNotEmpty()) {
            throw GradleException(problems.joinToString("\n", "JNI exports of :${moduleName.get()} drifted:\n") { "  - $it" })
        }
    }
}
