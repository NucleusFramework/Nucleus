package dev.nucleusframework.desktop.application.internal.analyzer.detectors

import dev.nucleusframework.desktop.application.internal.analyzer.MethodSignature
import dev.nucleusframework.desktop.application.internal.analyzer.ReflectionEntry
import dev.nucleusframework.desktop.application.internal.analyzer.ResourcePattern
import java.io.InputStream
import java.util.jar.JarFile

/**
 * Detects ServiceLoader service providers by scanning META-INF/services/ files in JARs.
 *
 * Each service file produces:
 * - Reflection entries for each implementation class (with no-arg constructor)
 * - A resource pattern for the service file itself
 */
public object ServiceLoaderDetector {
    /** Reflection entries and resource patterns discovered from `META-INF/services/` files. */
    public data class ServiceResult(
        val reflectionEntries: Set<ReflectionEntry>,
        val resourcePatterns: Set<ResourcePattern>,
    )

    /** Scans [jarFile] for `META-INF/services/` descriptors and returns the discovered [ServiceResult]. */
    public fun detect(jarFile: JarFile): ServiceResult {
        val reflectionEntries = mutableSetOf<ReflectionEntry>()
        val resourcePatterns = mutableSetOf<ResourcePattern>()

        for (entry in jarFile.entries()) {
            if (entry.isDirectory || !isServiceFile(entry.name)) continue

            resourcePatterns.add(ResourcePattern(glob = entry.name))

            val implementations = parseServiceFile(jarFile.getInputStream(entry))
            for (impl in implementations) {
                reflectionEntries.add(
                    ReflectionEntry(
                        type = impl,
                        methods = setOf(MethodSignature("<init>", emptyList())),
                    ),
                )
            }
        }

        return ServiceResult(reflectionEntries, resourcePatterns)
    }

    // A file directly under META-INF/services/, named after the service interface.
    private fun isServiceFile(entryName: String): Boolean {
        if (!entryName.startsWith("META-INF/services/")) return false
        val serviceName = entryName.removePrefix("META-INF/services/")
        return serviceName.isNotEmpty() && !serviceName.contains('/')
    }

    /**
     * Parses a META-INF/services/ file, returning implementation class names.
     */
    public fun parseServiceFile(input: InputStream): List<String> =
        input.bufferedReader().useLines { lines ->
            lines
                .map { it.substringBefore('#').trim() }
                .filter { it.isNotEmpty() }
                .toList()
        }
}
