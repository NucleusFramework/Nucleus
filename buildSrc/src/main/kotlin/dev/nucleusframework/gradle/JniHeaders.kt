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
import org.objectweb.asm.Label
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

/** A Kotlin method native code calls, marked `@NativeImageAccess(jni = true)`. */
internal data class CallbackMethod(
    /** Internal name of the declaring class, `dev/nucleusframework/foo/Bridge`. */
    val owner: String,
    val name: String,
    val descriptor: String,
    val isStatic: Boolean,
    /** Kotlin's parameter names (local variable table), `null` where the class file has none. */
    val parameterNames: List<String?>,
)

private const val NATIVE_IMAGE_ACCESS = "Ldev/nucleusframework/graalvm/annotations/NativeImageAccess;"

/** Returns every method of [classes] annotated `@NativeImageAccess(jni = true)`, constructors aside. */
internal fun scanCallbacks(classes: Iterable<File>): List<CallbackMethod> =
    classes
        .filter { it.name.endsWith(".class") && !it.name.endsWith("\$DefaultImpls.class") }
        .flatMap { file ->
            val found = mutableListOf<CallbackMethod>()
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
                        if (name == "<init>" || name == "<clinit>" || access and Opcodes.ACC_SYNTHETIC != 0) return null
                        val isStatic = access and Opcodes.ACC_STATIC != 0
                        val arguments = Type.getArgumentTypes(descriptor)
                        // Local variable slot of each parameter: `this` takes slot 0, long / double two slots.
                        val slots = arguments.runningFold(if (isStatic) 0 else 1) { slot, type -> slot + type.size }
                        val names = arrayOfNulls<String>(arguments.size)
                        var jni = false
                        return object : MethodVisitor(Opcodes.ASM9) {
                            override fun visitAnnotation(
                                annotationDescriptor: String,
                                visible: Boolean,
                            ): AnnotationVisitor? =
                                if (annotationDescriptor != NATIVE_IMAGE_ACCESS) {
                                    null
                                } else {
                                    object : AnnotationVisitor(Opcodes.ASM9) {
                                        override fun visit(
                                            name: String?,
                                            value: Any?,
                                        ) {
                                            if (name == "jni" && value == true) jni = true
                                        }
                                    }
                                }

                            override fun visitLocalVariable(
                                name: String,
                                descriptor: String?,
                                signature: String?,
                                start: Label?,
                                end: Label?,
                                index: Int,
                            ) {
                                val parameter = slots.indexOf(index)
                                if (parameter in names.indices && names[parameter] == null) names[parameter] = name
                            }

                            override fun visitEnd() {
                                if (jni) found += CallbackMethod(owner, name, descriptor, isStatic, names.toList())
                            }
                        }
                    }
                },
                ClassReader.SKIP_FRAMES,
            )
            found
        }.sortedWith(compareBy({ it.owner }, { it.name }, { it.descriptor }))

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

/**
 * The module header: one `JNIEXPORT` prototype per native method, grouped by class, then the
 * `nucleus_call_*` / `nucleus_cb_*` helpers of each [callbacks] method.
 */
internal fun renderJniHeader(
    moduleName: String,
    methods: List<NativeMethod>,
    callbacks: List<CallbackMethod> = emptyList(),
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
        if (callbacks.isNotEmpty()) appendLine("#include \"../../../../../native-common/nucleus_jni.h\"")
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
                appendLine("JNIEXPORT ${cType(type.returnType)} JNICALL ${symbols.getValue(method)}(${parameters.joinToString()});")
            }
        }
        appendLine()
        appendLine("#ifdef __cplusplus")
        appendLine("}")
        appendLine("#endif")
        if (callbacks.isNotEmpty()) {
            appendLine()
            appendLine("/*")
            appendLine(" * Kotlin methods native code calls (@NativeImageAccess(jni = true)). nucleus_call_* runs on a")
            appendLine(" * thread the JVM knows and leaves any exception pending, a failed class or method lookup")
            appendLine(" * included (the result is then 0 / NULL); nucleus_cb_* (primitive or void results) attaches the")
            appendLine(" * thread when needed, reports and clears any exception, then detaches. Receivers must be")
            appendLine(" * references valid on the calling thread (global references across threads).")
            appendLine(" */")
            val names = callbackHelperNames(callbacks)
            for (callback in callbacks) append(renderCallback(callback, names.getValue(callback)))
        }
        appendLine()
        appendLine("#endif /* $guard */")
    }
}

/** `<SimpleClass>_<method>`, or the mangled class name where two classes of the module share one. */
private fun callbackHelperNames(callbacks: List<CallbackMethod>): Map<CallbackMethod, String> {
    fun simple(owner: String) = owner.substringAfterLast('/').replace('$', '_')
    val ambiguous = callbacks.map { it.owner }.distinct().groupBy(::simple).filterValues { it.size > 1 }.keys
    val overloaded = callbacks.groupingBy { it.owner to it.name }.eachCount().filterValues { it > 1 }.keys
    return callbacks.associateWith {
        val owner = if (simple(it.owner) in ambiguous) mangleJni(it.owner) else simple(it.owner)
        val base = "${owner}_${it.name.replace(Regex("[^A-Za-z0-9_]"), "_")}"
        if ((it.owner to it.name) in overloaded) "${base}__${mangleJni(it.descriptor.substringAfter('(').substringBefore(')'))}" else base
    }
}

/** Identifiers a parameter name may not take in a helper: C / C++ keywords and the helpers' own locals. */
private val RESERVED_NAMES =
    setOf(
        "env", "vm", "cls", "mid", "attached", "result", "receiver", "auto", "bool", "break", "case", "catch",
        "char", "class", "const", "continue", "default", "delete", "do", "double", "else", "enum", "extern",
        "float", "for", "friend", "goto", "if", "inline", "int", "long", "namespace", "new", "operator",
        "private", "protected", "public", "register", "return", "short", "signed", "sizeof", "static",
        "struct", "switch", "template", "this", "throw", "try", "typedef", "union", "unsigned", "using",
        "virtual", "void", "volatile", "while", "id", "self", "super", "nil", "YES", "NO",
    )

private val C_IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]*")

/** The JNI `Call<Kind>Method` family for [type]. */
private fun callKind(type: Type): String =
    when (type.sort) {
        Type.VOID -> "Void"
        Type.BOOLEAN -> "Boolean"
        Type.CHAR -> "Char"
        Type.BYTE -> "Byte"
        Type.SHORT -> "Short"
        Type.INT -> "Int"
        Type.FLOAT -> "Float"
        Type.LONG -> "Long"
        Type.DOUBLE -> "Double"
        else -> "Object"
    }

private fun renderCallback(
    callback: CallbackMethod,
    helper: String,
): String {
    val type = Type.getMethodType(callback.descriptor)
    val returnType = cType(type.returnType)
    val isObject = type.returnType.sort == Type.OBJECT || type.returnType.sort == Type.ARRAY
    val failure =
        when {
            type.returnType.sort == Type.VOID -> "return;"
            isObject -> "return NULL;"
            else -> "return 0;"
        }
    val arguments =
        type.argumentTypes.mapIndexed { i, argument ->
            val kotlinName = callback.parameterNames.getOrNull(i)
            val name =
                if (kotlinName != null && kotlinName.matches(C_IDENTIFIER) && kotlinName !in RESERVED_NAMES) kotlinName else "arg$i"
            cType(argument) to name
        }
    val receiver = if (callback.isStatic) emptyList() else listOf("jobject" to "receiver")
    val declared = (receiver + arguments).joinToString("") { (t, n) -> ", $t $n" }
    val passed = (receiver + arguments).joinToString("") { (_, n) -> ", $n" }
    val target = if (callback.isStatic) "cls" else "receiver"
    val static = if (callback.isStatic) "Static" else ""
    val call = "NUCLEUS_JNI_ENV_FN(env)->Call$static${callKind(type.returnType)}Method(env, $target, mid${arguments.joinToString("") { ", ${it.second}" }})"
    val cast = if (isObject && returnType != "jobject") "($returnType)" else ""
    return buildString {
        appendLine()
        appendLine("/* ${Type.getObjectType(callback.owner).className}.${callback.name}${callback.descriptor} */")
        appendLine("static inline $returnType nucleus_call_$helper(JNIEnv *env$declared) {")
        appendLine("    static jclass cls;")
        appendLine("    static jmethodID mid;")
        appendLine(
            "    if (!nucleus_jni_resolve_method(env, &cls, &mid, \"${callback.owner}\", \"${callback.name}\", " +
                "\"${callback.descriptor}\", ${if (callback.isStatic) "JNI_TRUE" else "JNI_FALSE"})) $failure",
        )
        appendLine(if (type.returnType.sort == Type.VOID) "    $call;" else "    return $cast$call;")
        appendLine("}")
        // A local reference returned after a detach would already be dead: no nucleus_cb_ for objects.
        if (isObject) return@buildString
        appendLine("static inline $returnType nucleus_cb_$helper(JavaVM *vm$declared) {")
        appendLine("    jboolean attached;")
        appendLine("    JNIEnv *env = nucleus_jni_enter(vm, &attached);")
        appendLine("    if (env == NULL) $failure")
        if (type.returnType.sort == Type.VOID) {
            appendLine("    nucleus_call_$helper(env$passed);")
        } else {
            appendLine("    $returnType result = nucleus_call_$helper(env$passed);")
        }
        appendLine("    nucleus_jni_clear_exception(env);")
        appendLine("    nucleus_jni_leave(vm, attached);")
        if (type.returnType.sort != Type.VOID) appendLine("    return result;")
        appendLine("}")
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

    /** The module's `@NativeImageAccess(jni = true)` methods. */
    internal fun callbacks(): List<CallbackMethod> = scanCallbacks(classes.asFileTree.files)

    /** The header text, or `null` when the module needs none (nothing to declare, or no C sources). */
    internal fun expectedHeader(): String? {
        val methods = methods()
        val callbacks = callbacks()
        if (methods.isEmpty() && callbacks.isEmpty() || !hasCSources()) return null
        return renderJniHeader(moduleName.get(), methods, callbacks)
    }

    /** Whether the module has C-family sources, i.e. something able to include the header. */
    internal fun hasCSources(): Boolean = nativeSources.files.any { it.extension in C_SOURCE_EXTENSIONS }
}

/** Rewrites the module's JNI header from its compiled `external fun` declarations. */
abstract class GenerateJniHeadersTask : JniHeaderTask() {
    /** Writes or deletes the header. */
    @TaskAction
    fun generate() {
        val header = headerFile.get().asFile
        val expected = expectedHeader()
        if (expected == null) {
            header.delete()
            return
        }
        header.parentFile.mkdirs()
        header.writeText(expected)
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

        val expected = expectedHeader()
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
