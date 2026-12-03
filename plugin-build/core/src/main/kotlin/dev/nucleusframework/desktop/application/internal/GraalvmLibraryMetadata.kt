package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.core.CoreJson
import dev.nucleusframework.core.NucleusLogger
import dev.nucleusframework.desktop.application.internal.analyzer.ResourcePattern
import dev.nucleusframework.desktop.application.internal.analyzer.buildReachabilityMetadataJson
import java.io.File

private const val LIBRARY_METADATA_RESOURCE_DIR = "nucleus/graalvm/library-metadata"

/** Per-library metadata files that only matter for GUI (non-headless) images. */
private val HEADLESS_SKIP_METADATA =
    setOf(
        "jdk-awt.json",
        "jdk-fonts.json",
        "jdk-graphics2d.json",
        "skia-skiko.json",
        "composetray.json",
        "compose-ui.json",
        "compose-mediaplayer.json",
        "compose-webview-wry.json",
    )

/** Summary counts returned by [filterLibraryMetadata]. */
public data class LibraryMetadataFilterResult(
    val includedCount: Int,
    val skippedCount: Int,
)

/**
 * Filters bundled per-library GraalVM metadata (`nucleus/graalvm/library-metadata/`) against
 * [classpathFiles] and writes the merged `reachability-metadata.json` into [outputDir].
 *
 * Each per-library file may declare `_meta.matchPackages`. If present, the file is only included
 * when at least one classpath entry contains classes under one of those package prefixes.
 * Files without `matchPackages` are always included unless skipped by [headless].
 */
@Suppress("LongParameterList")
public fun filterLibraryMetadata(
    classpathFiles: Collection<File>,
    targetJavaVersion: Int,
    headless: Boolean,
    outputDir: File,
    logger: NucleusLogger,
    classLoader: ClassLoader = LibraryMetadataFilterResult::class.java.classLoader,
): LibraryMetadataFilterResult {
    val classpathPackages = buildClasspathPackageIndex(classpathFiles, targetJavaVersion)

    val index =
        classLoader
            .getResourceAsStream("$LIBRARY_METADATA_RESOURCE_DIR/index.txt")
            ?.bufferedReader()
            ?.readLines()
            ?.filter { it.isNotBlank() }
            .orEmpty()

    val mergedReflection = mutableListOf<Any?>()
    val mergedResources = mutableListOf<Any?>()
    var includedCount = 0

    val (headlessSkipped, candidates) = index.partition { headless && it in HEADLESS_SKIP_METADATA }
    var skippedCount = headlessSkipped.size
    for (fileName in candidates) {
        val root = readLibraryMetadata(classLoader, "$LIBRARY_METADATA_RESOURCE_DIR/$fileName") ?: continue
        if (matchesClasspath(root, classpathPackages)) {
            includedCount++

            @Suppress("UNCHECKED_CAST")
            val reflection = root["reflection"] as? List<Any?>
            if (reflection != null) mergedReflection.addAll(reflection)

            @Suppress("UNCHECKED_CAST")
            val resources = root["resources"] as? List<Any?>
            if (resources != null) mergedResources.addAll(resources)
        } else {
            skippedCount++
            logger.info("Skipping $fileName: no matching packages on classpath")
        }
    }

    val merged = linkedMapOf<String, Any?>()
    if (mergedReflection.isNotEmpty()) merged["reflection"] = mergedReflection
    if (mergedResources.isNotEmpty()) merged["resources"] = mergedResources

    outputDir.mkdirs()
    File(outputDir, "reachability-metadata.json").writeText(CoreJson.toPrettyJson(merged) + "\n")

    logger.lifecycle(
        "Library metadata: included $includedCount files, skipped $skippedCount conditional files",
    )
    return LibraryMetadataFilterResult(includedCount = includedCount, skippedCount = skippedCount)
}

/**
 * Generates a `reachability-metadata.json` in [outputDir] with one resource glob per top-level
 * entry of [resourceDirs], skipping hidden entries and `META-INF`.
 *
 * Returns the number of registered resource globs.
 */
public fun generateProjectResourceMetadata(
    resourceDirs: Iterable<File>,
    outputDir: File,
    logger: NucleusLogger,
): Int {
    val globs = sortedSetOf<String>()
    for (dir in resourceDirs) {
        if (!dir.isDirectory) continue
        dir.listFiles()?.forEach { child ->
            val name = child.name
            // META-INF is handled by the auto-included native-image.properties globs
            // (META-INF/services/*) and may carry signatures/manifests we must not embed.
            if (name.startsWith(".") || name == "META-INF") return@forEach
            globs += if (child.isDirectory) "$name/**" else name
        }
    }

    val patterns = globs.map { ResourcePattern(glob = it) }.toSet()

    outputDir.mkdirs()
    File(outputDir, "reachability-metadata.json")
        .writeText(buildReachabilityMetadataJson(emptySet(), emptySet(), patterns))

    logger.lifecycle(
        "Project resource metadata: registered ${patterns.size} resource glob(s) for native-image",
    )
    return patterns.size
}

private fun readLibraryMetadata(
    classLoader: ClassLoader,
    resourcePath: String,
): Map<String, Any?>? {
    val stream = classLoader.getResourceAsStream(resourcePath) ?: return null

    @Suppress("UNCHECKED_CAST")
    return CoreJson.parse(stream.bufferedReader().use { it.readText() }) as? Map<String, Any?>
}

/** A file without `_meta.matchPackages` always matches. */
private fun matchesClasspath(
    root: Map<String, Any?>,
    classpathPackages: Set<String>,
): Boolean {
    @Suppress("UNCHECKED_CAST")
    val meta = root["_meta"] as? Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    val matchPackages = meta?.get("matchPackages") as? List<String> ?: return true
    return matchPackages.any { prefix -> classpathPackages.any { it.startsWith(prefix) } }
}
