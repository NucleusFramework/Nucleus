package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.EmbeddedResources
import dev.nucleusframework.cli.core.FileUtils
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Result of rewriting JARs for sandboxed store distributions (Mac App Store PKG / Flatpak). */
data class SandboxStripResult(
    val rewrittenJars: List<File>,
    val mainJar: File,
    val extractedNativesDir: File,
    val manifestFile: File,
)

/**
 * Strips native libraries from dependency JARs for sandboxed distributions, replaces each entry
 * with a deterministic marker, extracts the real native library into a sidecar directory, writes
 * `nucleus-sandbox-manifest.properties`, rewrites `System.load(String)` / `Runtime.load(String)`
 * call sites via ASM to route through `dev.nucleusframework.sandbox.NucleusSandboxLoader`, and
 * injects `nucleus-sandbox-shim.jar` onto the classpath.
 */
internal object SandboxJarProcessor {
    private const val MAGIC = "NUCLEUS-SANDBOX-MARKER"
    const val MANIFEST_FILENAME = "nucleus-sandbox-manifest.properties"
    const val SHIM_JAR_NAME = "nucleus-sandbox-shim.jar"
    private const val SHIM_OWNER = "dev/nucleusframework/sandbox/NucleusSandboxLoader"
    private const val LOAD_DESC = "(Ljava/lang/String;)V"

    /** Processes [jars] for a sandboxed build under [workDir]. */
    fun process(
        jars: List<File>,
        mainJar: File,
        keepNativeLibsInJar: List<String>,
        workDir: File,
        logger: CliLogger,
    ): SandboxStripResult {
        val jarsOutDir = FileUtils.cleanDir(workDir.resolve("sandbox-jars"))
        val nativesDir = FileUtils.cleanDir(workDir.resolve("sandbox-natives"))
        val manifest = Properties()
        var markedCount = 0
        var rewrittenClasses = 0

        val outJars = mutableListOf<File>()
        var resolvedMainJar = mainJar

        for (jar in jars) {
            val mangled = FileUtils.mangledJarName(jar)
            val destJar = jarsOutDir.resolve(mangled)
            val keepVerbatim = keepNativeLibsInJar.any { pattern -> jar.name.contains(pattern) }

            if (keepVerbatim) {
                jar.copyTo(destJar, overwrite = true)
            } else {
                val stats = rewriteSingleJar(jar, destJar, mangled, nativesDir, manifest)
                markedCount += stats.first
                rewrittenClasses += stats.second
            }

            outJars += destJar
            if (jar.canonicalFile == mainJar.canonicalFile) {
                resolvedMainJar = destJar
            }
        }

        // Inject the embedded sandbox runtime shim JAR onto the classpath.
        val shimJar = EmbeddedResources.extractTo(EmbeddedResources.SANDBOX_SHIM_JAR, jarsOutDir.resolve(SHIM_JAR_NAME))
        outJars += shimJar

        val manifestFile = nativesDir.resolve(MANIFEST_FILENAME)
        manifestFile.outputStream().buffered().use { manifest.store(it, null) }

        logger.info(
            "Sandbox JAR processing: $markedCount native entries redirected, " +
                "$rewrittenClasses classes rewritten, injected $SHIM_JAR_NAME",
        )
        return SandboxStripResult(
            rewrittenJars = outJars,
            mainJar = resolvedMainJar,
            extractedNativesDir = nativesDir,
            manifestFile = manifestFile,
        )
    }

    private fun rewriteSingleJar(
        source: File,
        target: File,
        mangledName: String,
        nativesDir: File,
        manifest: Properties,
    ): Pair<Int, Int> {
        var marked = 0
        var rewrittenClasses = 0
        ZipInputStream(BufferedInputStream(source.inputStream())).use { zis ->
            ZipOutputStream(BufferedOutputStream(FileOutputStream(target))).use { zos ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val (m, r) = rewriteZipEntry(entry, zis, zos, mangledName, nativesDir, manifest)
                    marked += m
                    rewrittenClasses += r
                    entry = zis.nextEntry
                }
            }
        }
        return marked to rewrittenClasses
    }

    private fun rewriteZipEntry(
        entry: ZipEntry,
        zis: ZipInputStream,
        zos: ZipOutputStream,
        mangledName: String,
        nativesDir: File,
        manifest: Properties,
    ): Pair<Int, Int> {
        val name = entry.name
        val isSig =
            name.startsWith("META-INF/") &&
                (name.endsWith(".SF") || name.endsWith(".DSA") || name.endsWith(".RSA"))
        if (isSig) return 0 to 0

        return when {
            entry.isDirectory -> {
                zos.putNextEntry(ZipEntry(name).apply { time = entry.time })
                zos.closeEntry()
                0 to 0
            }
            CleanNativeLibsProcessor.isNativeLibEntry(name) -> {
                val originalBytes = zis.readBytes()
                val bundledName = name.substringAfterLast('/')
                nativesDir.resolve(bundledName).writeBytes(originalBytes)
                val markerBytes = "$MAGIC\njar=$mangledName\nentry=$name\n".toByteArray(Charsets.UTF_8)
                manifest[FileUtils.sha256Hex(markerBytes)] = bundledName
                manifest[FileUtils.sha256Hex(originalBytes)] = bundledName
                zos.putNextEntry(ZipEntry(name).apply { time = entry.time })
                zos.write(markerBytes)
                zos.closeEntry()
                1 to 0
            }
            name.endsWith(".class") -> {
                val raw = zis.readBytes()
                val rewritten = rewriteSystemLoadCalls(raw)
                zos.putNextEntry(ZipEntry(name).apply { time = entry.time })
                zos.write(rewritten)
                zos.closeEntry()
                0 to if (rewritten !== raw) 1 else 0
            }
            else -> {
                zos.putNextEntry(ZipEntry(name).apply { time = entry.time })
                zis.copyTo(zos)
                zos.closeEntry()
                0 to 0
            }
        }
    }

    internal fun rewriteSystemLoadCalls(input: ByteArray): ByteArray {
        val reader = ClassReader(input)
        val writer = ClassWriter(reader, ClassWriter.COMPUTE_MAXS)
        var changed = false
        reader.accept(
            object : ClassVisitor(Opcodes.ASM9, writer) {
                override fun visitMethod(
                    access: Int,
                    name: String?,
                    descriptor: String?,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor {
                    val inner = super.visitMethod(access, name, descriptor, signature, exceptions)
                    return object : MethodVisitor(Opcodes.ASM9, inner) {
                        override fun visitMethodInsn(
                            opcode: Int,
                            owner: String?,
                            mName: String?,
                            mDesc: String?,
                            isInterface: Boolean,
                        ) {
                            if (!isInterface && mDesc == LOAD_DESC) {
                                val isSystemLoad =
                                    opcode == Opcodes.INVOKESTATIC && owner == "java/lang/System" && mName == "load"
                                val isRuntimeLoad =
                                    opcode == Opcodes.INVOKEVIRTUAL && owner == "java/lang/Runtime" && mName == "load"
                                if (isSystemLoad) {
                                    changed = true
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC, SHIM_OWNER, "load", LOAD_DESC, false)
                                    return
                                }
                                if (isRuntimeLoad) {
                                    changed = true
                                    super.visitInsn(Opcodes.SWAP)
                                    super.visitInsn(Opcodes.POP)
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC, SHIM_OWNER, "load", LOAD_DESC, false)
                                    return
                                }
                            }
                            super.visitMethodInsn(opcode, owner, mName, mDesc, isInterface)
                        }
                    }
                }
            },
            0,
        )
        return if (changed) writer.toByteArray() else input
    }
}
