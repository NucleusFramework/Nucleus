package dev.nucleusframework.desktop.application.internal.files

import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

private const val SERVICES_PREFIX = "META-INF/services/"
private val SIGNATURE_SUFFIXES = listOf(".SF", ".DSA", ".RSA", ".EC")

/** Options controlling [CoreJarFlattener.flatten]. */
internal data class CoreJarFlattenOptions(
    val mainClass: String? = null,
    val dropEntries: Set<String> = emptySet(),
    val stripSignatures: Boolean = false,
    val stripModuleInfo: Boolean = false,
    val preserveManifest: Boolean = true,
    val deduplicateServices: Boolean = false,
    val preserveTimestamps: Boolean = true,
)

/**
 * Merges multiple JARs (and optional plain files) into a single JAR while concatenating or
 * deduplicating `META-INF/services/` provider files.
 */
internal object CoreJarFlattener {
    /**
     * Flattens [jars] and [plainFiles] into [outputJar] according to [options].
     */
    fun flatten(
        jars: List<File>,
        outputJar: File,
        plainFiles: List<File> = emptyList(),
        options: CoreJarFlattenOptions = CoreJarFlattenOptions(),
    ): File {
        outputJar.parentFile?.mkdirs()
        if (outputJar.exists()) outputJar.delete()

        val seenEntries = hashSetOf<String>()
        if (!options.preserveManifest) {
            seenEntries += "META-INF/MANIFEST.MF"
        }
        val serviceProviders = linkedMapOf<String, MutableCollection<String>>()

        openOutputStream(outputJar, options).use { out ->
            for (jar in jars) {
                if (!jar.isFile) continue
                mergeJar(jar, out, seenEntries, serviceProviders, options)
            }
            for (file in plainFiles) {
                if (!file.isFile) continue
                writePlainFile(file, out, seenEntries, options)
            }
            writeMergedServices(out, serviceProviders, options)
        }
        return outputJar
    }

    private fun openOutputStream(
        outputJar: File,
        options: CoreJarFlattenOptions,
    ): ZipOutputStream {
        val buffered = BufferedOutputStream(FileOutputStream(outputJar))
        if (options.preserveManifest) {
            return ZipOutputStream(buffered)
        }
        val manifest =
            Manifest().apply {
                mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
                val main = options.mainClass
                if (!main.isNullOrBlank()) {
                    mainAttributes[Attributes.Name.MAIN_CLASS] = main
                }
            }
        return JarOutputStream(buffered, manifest)
    }

    private fun mergeJar(
        jar: File,
        out: ZipOutputStream,
        seenEntries: MutableSet<String>,
        serviceProviders: MutableMap<String, MutableCollection<String>>,
        options: CoreJarFlattenOptions,
    ) {
        val canStreamDirectly =
            options.preserveTimestamps &&
                !options.stripSignatures &&
                !options.stripModuleInfo &&
                options.dropEntries.isEmpty()
        if (canStreamDirectly) {
            ZipInputStream(FileInputStream(jar).buffered()).use { zin ->
                var entry = zin.nextEntry
                while (entry != null) {
                    processEntry(entry, zin, out, seenEntries, serviceProviders, options)
                    entry = zin.nextEntry
                }
            }
            return
        }
        ZipFile(jar).use { zip ->
            for (entry in zip.entries()) {
                zip.getInputStream(entry).use { input ->
                    processEntry(entry, input, out, seenEntries, serviceProviders, options)
                }
            }
        }
    }

    private fun processEntry(
        entry: ZipEntry,
        input: InputStream,
        out: ZipOutputStream,
        seenEntries: MutableSet<String>,
        serviceProviders: MutableMap<String, MutableCollection<String>>,
        options: CoreJarFlattenOptions,
    ) {
        val name = entry.name
        if (shouldSkip(name, options)) return
        if (entry.isDirectory) {
            // Directory entries are kept (once): ClassLoader.getResource("some/dir/") only finds
            // a directory of a JAR through its entry.
            if (seenEntries.add(name)) {
                out.withNewEntry(JarEntry(name).apply { time = if (options.preserveTimestamps) entry.time else 0L }) {}
            }
            return
        }
        if (isServiceFile(name)) {
            collectServiceLines(name, input, serviceProviders, options.deduplicateServices)
            return
        }
        if (!seenEntries.add(name)) return
        if (options.preserveTimestamps) {
            copyZipEntry(entry, input, out)
        } else {
            out.withNewEntry(JarEntry(name).apply { time = 0L }) {
                input.copyTo(out)
            }
        }
    }

    private fun writePlainFile(
        file: File,
        out: ZipOutputStream,
        seenEntries: MutableSet<String>,
        options: CoreJarFlattenOptions,
    ) {
        if (!seenEntries.add(file.name)) return
        FileInputStream(file).use { input ->
            val entry = if (options.preserveTimestamps) ZipEntry(file.name) else JarEntry(file.name).apply { time = 0L }
            out.withNewEntry(entry) {
                input.copyTo(out)
            }
        }
    }

    private fun writeMergedServices(
        out: ZipOutputStream,
        serviceProviders: Map<String, MutableCollection<String>>,
        options: CoreJarFlattenOptions,
    ) {
        for ((name, entries) in serviceProviders) {
            if (entries.isEmpty()) continue
            val content =
                if (options.deduplicateServices) {
                    entries.joinToString("\n") + "\n"
                } else {
                    entries.joinToString("\n")
                }
            val bytes = content.toByteArray(Charsets.UTF_8)
            val entry =
                if (options.preserveTimestamps) {
                    ZipEntry(name)
                } else {
                    JarEntry(name).apply { time = 0L }
                }
            copyZipEntry(entry, ByteArrayInputStream(bytes), out)
        }
    }

    private fun collectServiceLines(
        name: String,
        input: InputStream,
        serviceProviders: MutableMap<String, MutableCollection<String>>,
        deduplicate: Boolean,
    ) {
        if (deduplicate) {
            val set = serviceProviders.getOrPut(name) { linkedSetOf() }
            input.bufferedReader(Charsets.UTF_8).readLines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .forEach { set += it }
        } else {
            val text = input.readBytes().toString(Charsets.UTF_8).trim()
            if (text.isNotEmpty()) {
                serviceProviders.getOrPut(name) { mutableListOf() }.add(text)
            }
        }
    }

    private fun isServiceFile(name: String): Boolean =
        name.startsWith(SERVICES_PREFIX) &&
            name.length > SERVICES_PREFIX.length &&
            '/' !in name.substring(SERVICES_PREFIX.length)

    private fun shouldSkip(
        name: String,
        options: CoreJarFlattenOptions,
    ): Boolean {
        if (name in options.dropEntries) return true
        if (!options.preserveManifest && name.equals("META-INF/MANIFEST.MF", ignoreCase = true)) return true
        if (options.stripModuleInfo && name.equals("module-info.class", ignoreCase = true)) return true
        if (options.stripSignatures && name.startsWith("META-INF/") && SIGNATURE_SUFFIXES.any { name.endsWith(it) }) {
            return true
        }
        return false
    }
}
