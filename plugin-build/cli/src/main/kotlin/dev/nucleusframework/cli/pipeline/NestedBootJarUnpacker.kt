package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.desktop.application.internal.files.cleanDir
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest

/**
 * Unpacks Spring Boot / Kotlin Toolchain nested executable JARs (`BOOT-INF/classes/` and
 * `BOOT-INF/lib/` JARs) into a flat classpath so `jdeps`, `jlink`, `jpackage`, Compose bytecode
 * transforms, native library cleanup, ProGuard, and GraalVM can inspect every dependency JAR.
 */
internal object NestedBootJarUnpacker {
    private const val CLASSES_PREFIX = "BOOT-INF/classes/"
    private const val LIB_PREFIX = "BOOT-INF/lib/"

    /** Reads trimmed non-blank [attributeName] from [manifest], or `null`. */
    fun readManifestAttribute(
        manifest: Manifest?,
        attributeName: String,
    ): String? = manifest?.mainAttributes?.getValue(attributeName)?.trim()?.takeIf { it.isNotEmpty() }

    /** Reads `Start-Class` (Spring Boot / Kotlin Toolchain) or `Main-Class` from [manifest], or `null`. */
    fun readEntryPointClass(manifest: Manifest?): String? =
        readManifestAttribute(manifest, "Start-Class") ?: readManifestAttribute(manifest, "Main-Class")

    /** Returns `true` if [jar] contains nested JARs under `BOOT-INF/lib/`. */
    fun isNestedBootJar(jar: File): Boolean =
        runCatching {
            JarFile(jar).use { jf ->
                jf.entries().asSequence().any { entry ->
                    entry.name.startsWith(LIB_PREFIX) && entry.name.endsWith(".jar")
                }
            }
        }.getOrDefault(false)

    /**
     * Unpacks [jar] into [unpackDir], returning `(runtimeJars, mainClassesJar, isUberJar = false)`.
     */
    fun unpack(
        jar: File,
        unpackDir: File,
        logger: CliLogger,
    ): Triple<List<File>, File, Boolean> {
        cleanDir(unpackDir)
        val libDir = unpackDir.resolve("lib").apply { mkdirs() }
        val classesJar = unpackDir.resolve("${jar.nameWithoutExtension}-classes.jar")
        val unpackedLibs = mutableListOf<File>()

        JarFile(jar).use { jf ->
            val startClass = readManifestAttribute(jf.manifest, "Start-Class")
            JarOutputStream(classesJar.outputStream().buffered()).use { jos ->
                writeManifest(jos, startClass)
                val seenEntries = hashSetOf("META-INF/MANIFEST.MF")
                for (entry in jf.entries().asSequence()) {
                    if (entry.isDirectory) continue
                    handleEntry(jf, entry, jos, seenEntries, libDir, unpackedLibs)
                }
            }
        }

        unpackedLibs.sortBy { it.name }
        logger.lifecycle(
            "Unpacked nested executable JAR ${jar.name} -> ${classesJar.name} + ${unpackedLibs.size} lib JARs",
        )
        return Triple(listOf(classesJar) + unpackedLibs, classesJar, false)
    }

    private fun writeManifest(
        jos: JarOutputStream,
        startClass: String?,
    ) {
        val manifestBytes =
            buildString {
                appendLine("Manifest-Version: 1.0")
                if (startClass != null) appendLine("Main-Class: $startClass")
            }.toByteArray(Charsets.UTF_8)
        jos.putNextEntry(JarEntry("META-INF/MANIFEST.MF"))
        jos.write(manifestBytes)
        jos.closeEntry()
    }

    private fun handleEntry(
        jf: JarFile,
        entry: JarEntry,
        jos: JarOutputStream,
        seenEntries: MutableSet<String>,
        libDir: File,
        unpackedLibs: MutableList<File>,
    ) {
        if (entry.name.startsWith(CLASSES_PREFIX)) {
            val rel = entry.name.removePrefix(CLASSES_PREFIX)
            if (rel.isEmpty() || !seenEntries.add(rel)) return
            jos.putNextEntry(JarEntry(rel))
            jf.getInputStream(entry).use { it.copyTo(jos) }
            jos.closeEntry()
        } else if (entry.name.startsWith(LIB_PREFIX) && entry.name.endsWith(".jar")) {
            val libName = entry.name.substringAfterLast('/')
            if (libName.isEmpty()) return
            val dest = libDir.resolve(libName)
            jf.getInputStream(entry).use { input ->
                dest.outputStream().buffered().use { output -> input.copyTo(output) }
            }
            unpackedLibs += dest
        }
    }
}
