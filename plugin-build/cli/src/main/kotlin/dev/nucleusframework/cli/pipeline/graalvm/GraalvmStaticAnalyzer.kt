package dev.nucleusframework.cli.pipeline.graalvm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import java.io.File
import java.util.jar.JarFile

private val staticPrettyJson = Json { prettyPrint = true }

/**
 * ASM static bytecode analyzer for GraalVM reachability metadata: discovers `Class.forName`,
 * `ServiceLoader.load`, `ResourceBundle.getBundle`, `native` JNI classes, and `META-INF/services/`.
 */
internal object GraalvmStaticAnalyzer {
    fun analyze(
        jars: List<File>,
        outputDir: File,
    ): GraalvmMetadataEngine.StaticAnalysisStats {
        val reflectionClasses = sortedSetOf<String>()
        val jniClasses = sortedSetOf<String>()
        val resourceBundles = sortedSetOf<String>()

        for (jar in jars) {
            if (jar.isFile) {
                scanJarForReachability(jar, reflectionClasses, jniClasses, resourceBundles)
            }
        }

        val metadata = buildReachabilityJson(reflectionClasses, jniClasses, resourceBundles)
        outputDir.mkdirs()
        outputDir
            .resolve("reachability-metadata.json")
            .writeText(staticPrettyJson.encodeToString(JsonObject.serializer(), metadata))
        return GraalvmMetadataEngine.StaticAnalysisStats(reflectionClasses.size, jniClasses.size, resourceBundles.size)
    }
}

private fun scanJarForReachability(
    jar: File,
    reflectionClasses: MutableSet<String>,
    jniClasses: MutableSet<String>,
    resourceBundles: MutableSet<String>,
) {
    runCatching {
        JarFile(jar).use { jf ->
            for (entry in jf.entries()) {
                if (entry.isDirectory) continue
                when {
                    entry.name.endsWith(".class") && !entry.name.endsWith("module-info.class") -> {
                        val bytes = jf.getInputStream(entry).use { it.readBytes() }
                        scanClassBytes(bytes, reflectionClasses, jniClasses, resourceBundles)
                    }
                    entry.name.startsWith("META-INF/services/") -> {
                        scanServiceDescriptor(jf, entry.name, reflectionClasses)
                    }
                }
            }
        }
    }
}

private fun scanServiceDescriptor(
    jarFile: JarFile,
    entryName: String,
    reflectionClasses: MutableSet<String>,
) {
    val serviceName = entryName.removePrefix("META-INF/services/")
    if (serviceName.isBlank() || '/' in serviceName) return
    reflectionClasses += serviceName
    val entry = jarFile.getEntry(entryName) ?: return
    jarFile.getInputStream(entry).bufferedReader().useLines { lines ->
        lines
            .map { it.substringBefore('#').trim() }
            .filter { it.isNotEmpty() && !it.contains(' ') }
            .forEach(reflectionClasses::add)
    }
}

private fun buildReachabilityJson(
    reflectionClasses: Set<String>,
    jniClasses: Set<String>,
    resourceBundles: Set<String>,
): JsonObject =
    buildJsonObject {
        if (reflectionClasses.isNotEmpty()) {
            put(
                "reflection",
                buildJsonArray {
                    for (cls in reflectionClasses) {
                        add(
                            buildJsonObject {
                                put("type", cls)
                                put("allDeclaredConstructors", true)
                                put("allPublicConstructors", true)
                                put("allDeclaredMethods", true)
                                put("allDeclaredFields", true)
                            },
                        )
                    }
                },
            )
        }
        if (jniClasses.isNotEmpty()) {
            put(
                "jni",
                buildJsonArray {
                    for (cls in jniClasses) {
                        add(
                            buildJsonObject {
                                put("type", cls)
                                put("allDeclaredMethods", true)
                                put("allDeclaredFields", true)
                            },
                        )
                    }
                },
            )
        }
        if (resourceBundles.isNotEmpty()) {
            put(
                "bundles",
                buildJsonArray {
                    for (bundle in resourceBundles) {
                        add(buildJsonObject { put("name", bundle) })
                    }
                },
            )
        }
    }

private fun scanClassBytes(
    bytes: ByteArray,
    reflectionClasses: MutableSet<String>,
    jniClasses: MutableSet<String>,
    resourceBundles: MutableSet<String>,
) {
    val reader = ClassReader(bytes)
    val dotClassName = reader.className.replace('/', '.')
    reader.accept(
        object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor? {
                if (access and Opcodes.ACC_NATIVE != 0) {
                    jniClasses += dotClassName
                    return null
                }
                return object : MethodVisitor(Opcodes.ASM9) {
                    private var lastString: String? = null
                    private var lastClass: String? = null

                    override fun visitLdcInsn(value: Any?) {
                        when (value) {
                            is String -> lastString = value
                            is Type -> if (value.sort == Type.OBJECT) lastClass = value.className
                        }
                    }

                    override fun visitMethodInsn(
                        opcode: Int,
                        owner: String,
                        methodName: String,
                        methodDesc: String,
                        isInterface: Boolean,
                    ) {
                        when {
                            owner == "java/lang/Class" && methodName == "forName" -> {
                                lastString?.takeIf(::looksLikeClassName)?.let(reflectionClasses::add)
                            }
                            owner == "java/util/ServiceLoader" && methodName == "load" -> {
                                lastClass?.let(reflectionClasses::add)
                            }
                            owner == "java/util/ResourceBundle" && methodName == "getBundle" -> {
                                lastString?.takeIf { it.isNotBlank() }?.let(resourceBundles::add)
                            }
                        }
                        lastString = null
                        lastClass = null
                    }
                }
            }
        },
        ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
    )
}

private fun looksLikeClassName(s: String): Boolean =
    s.contains('.') &&
        !s.contains(' ') &&
        !s.startsWith('.') &&
        !s.endsWith('.') &&
        s.all { it.isLetterOrDigit() || it == '.' || it == '$' || it == '_' }
