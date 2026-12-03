package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.core.CliLogger
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Merges multiple runtime JARs into a single self-contained uber JAR (used for `uber-jar`,
 * `nucleusOptimization.singleJar`, and GraalVM compilation), merging `META-INF/services/`
 * provider files and stripping signature files.
 */
internal object JarFlattener {
    private const val BYTES_PER_KIB = 1024L
    private val SIGNATURE_SUFFIXES = listOf(".SF", ".DSA", ".RSA", ".EC")

    /** Flattens [jars] into [outputJar] with `Main-Class` set to [mainClass]. */
    fun flatten(
        jars: List<File>,
        outputJar: File,
        mainClass: String,
        logger: CliLogger,
        dropEntries: Set<String> = emptySet(),
    ): File {
        outputJar.parentFile?.mkdirs()
        val seenEntries = hashSetOf("META-INF/MANIFEST.MF")
        val serviceFiles = linkedMapOf<String, LinkedHashSet<String>>()
        val manifest =
            Manifest().apply {
                mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
                if (mainClass.isNotBlank()) mainAttributes[Attributes.Name.MAIN_CLASS] = mainClass
            }

        JarOutputStream(BufferedOutputStream(FileOutputStream(outputJar)), manifest).use { jos ->
            jars.filter { it.isFile }.forEach { jar ->
                mergeJar(jar, jos, seenEntries, serviceFiles, dropEntries)
            }
            for ((servicePath, providers) in serviceFiles) {
                jos.putNextEntry(JarEntry(servicePath).apply { time = 0L })
                jos.write((providers.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8))
                jos.closeEntry()
            }
        }
        logger.info("Flattened ${jars.size} JARs into ${outputJar.name} (${outputJar.length() / BYTES_PER_KIB} KiB)")
        return outputJar
    }

    private fun mergeJar(
        jar: File,
        jos: JarOutputStream,
        seenEntries: MutableSet<String>,
        serviceFiles: MutableMap<String, LinkedHashSet<String>>,
        dropEntries: Set<String>,
    ) {
        ZipFile(jar).use { zip ->
            for (entry in zip.entries()) {
                mergeEntry(zip, entry, jos, seenEntries, serviceFiles, dropEntries)
            }
        }
    }

    private fun mergeEntry(
        zip: ZipFile,
        entry: ZipEntry,
        jos: JarOutputStream,
        seenEntries: MutableSet<String>,
        serviceFiles: MutableMap<String, LinkedHashSet<String>>,
        dropEntries: Set<String>,
    ) {
        val name = entry.name
        if (entry.isDirectory || shouldSkip(name, dropEntries)) return
        if (name.startsWith("META-INF/services/")) {
            val lines = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readLines() }
            val set = serviceFiles.getOrPut(name) { linkedSetOf() }
            lines.map { it.trim() }.filter { it.isNotEmpty() }.forEach { set += it }
            return
        }
        if (!seenEntries.add(name)) return
        jos.putNextEntry(JarEntry(name).apply { time = 0L })
        zip.getInputStream(entry).use { it.copyTo(jos) }
        jos.closeEntry()
    }

    private fun shouldSkip(
        name: String,
        dropEntries: Set<String>,
    ): Boolean {
        val isSig = name.startsWith("META-INF/") && SIGNATURE_SUFFIXES.any { name.endsWith(it) }
        return name in dropEntries ||
            name.equals("META-INF/MANIFEST.MF", ignoreCase = true) ||
            name.equals("module-info.class", ignoreCase = true) ||
            isSig
    }
}
