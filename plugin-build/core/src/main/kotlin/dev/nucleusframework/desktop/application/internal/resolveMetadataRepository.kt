@file:Suppress("ktlint:standard:filename")

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.core.CoreJson
import dev.nucleusframework.core.NucleusLogger
import java.io.File
import java.util.Properties
import java.util.jar.JarFile
import java.util.zip.ZipFile

/** Index of the `<hash>` segment relative to `files-2.1` in the Gradle cache layout. */
private const val GRADLE_CACHE_HASH_OFFSET = 4

/** Trailing `<name>/<version>/<file>` segments of the Maven local layout. */
private const val MAVEN_TRAILING_SEGMENTS = 3

/**
 * Maven coordinates of a runtime dependency JAR used to look up metadata in the Oracle
 * GraalVM reachability metadata repository.
 */
public data class ArtifactCoordinates(
    val group: String,
    val name: String,
    val version: String,
)

/**
 * Parses artifact coordinates from classpath JAR file paths.
 * Gradle caches JARs in: `~/.gradle/caches/modules-2/files-2.1/<group>/<name>/<version>/<hash>/<name>-<version>.jar`
 * Maven local stores in: `~/.m2/repository/<group-path>/<name>/<version>/<name>-<version>.jar`
 */
public fun parseArtifactsFromClasspath(files: Set<File>): List<ArtifactCoordinates> =
    files
        .asSequence()
        .filter { it.name.endsWith(".jar") }
        .mapNotNull { parseGradleCacheCoordinates(it) ?: parseMavenLocalCoordinates(it) }
        .distinctBy { "${it.group}:${it.name}" }
        .toList()

/**
 * Discovers Maven artifact coordinates from [files] by inspecting embedded
 * `META-INF/maven/.../pom.properties` entries inside each JAR and falling back to
 * [parseArtifactsFromClasspath] path parsing for JARs without `pom.properties`.
 */
public fun discoverMavenArtifactCoordinates(files: Collection<File>): List<ArtifactCoordinates> {
    val result = linkedMapOf<String, ArtifactCoordinates>()
    for (file in files) {
        if (!file.isFile || !file.name.endsWith(".jar")) continue
        val embedded = readPomPropertiesCoordinates(file)
        if (embedded.isNotEmpty()) {
            for (coord in embedded) {
                result.putIfAbsent("${coord.group}:${coord.name}", coord)
            }
        } else {
            val fromPath = parseGradleCacheCoordinates(file) ?: parseMavenLocalCoordinates(file)
            if (fromPath != null) {
                result.putIfAbsent("${fromPath.group}:${fromPath.name}", fromPath)
            }
        }
    }
    return result.values.toList()
}

private fun readPomPropertiesCoordinates(jarFile: File): List<ArtifactCoordinates> {
    val coords = mutableListOf<ArtifactCoordinates>()
    runCatching {
        JarFile(jarFile).use { jf ->
            for (entry in jf.entries()) {
                if (entry.name.startsWith("META-INF/maven/") && entry.name.endsWith("/pom.properties")) {
                    val props = Properties()
                    jf.getInputStream(entry).use { props.load(it) }
                    val g = props.getProperty("groupId")?.trim()
                    val a = props.getProperty("artifactId")?.trim()
                    val v = props.getProperty("version")?.trim()
                    if (!g.isNullOrEmpty() && !a.isNullOrEmpty() && !v.isNullOrEmpty()) {
                        coords += ArtifactCoordinates(group = g, name = a, version = v)
                    }
                }
            }
        }
    }
    return coords
}

/**
 * Gradle cache layout: `<cache-root>/modules-2/files-2.1/<group>/<name>/<version>/<hash>/<file>`
 */
private fun parseGradleCacheCoordinates(file: File): ArtifactCoordinates? {
    val parts = file.absolutePath.replace('\\', '/').split('/')
    val filesIdx = parts.indexOfLast { it == "files-2.1" }
    if (filesIdx < 0 || filesIdx + GRADLE_CACHE_HASH_OFFSET >= parts.size) return null
    return ArtifactCoordinates(
        group = parts[filesIdx + 1],
        name = parts[filesIdx + 2],
        version = parts[filesIdx + 3],
    )
}

/**
 * Maven local layout: `<repo-root>/<group-path>/<name>/<version>/<file>`
 * Group path uses '/' separators (e.g., `org/apache/lucene`).
 */
private fun parseMavenLocalCoordinates(file: File): ArtifactCoordinates? {
    val parts = file.absolutePath.replace('\\', '/').split('/')
    val repoIdx = parts.indexOfLast { it == "repository" }
    if (repoIdx < 0 || repoIdx + MAVEN_TRAILING_SEGMENTS >= parts.size) return null
    val version = parts[parts.size - 2]
    val name = parts[parts.size - MAVEN_TRAILING_SEGMENTS]
    val groupParts = parts.subList(repoIdx + 1, parts.size - MAVEN_TRAILING_SEGMENTS)
    if (groupParts.isEmpty()) return null
    return ArtifactCoordinates(
        group = groupParts.joinToString("."),
        name = name,
        version = version,
    )
}

/**
 * Resolves GraalVM reachability metadata from the Oracle repository for runtime dependencies.
 *
 * Extracts the pre-downloaded metadata repository ZIP, then for each runtime dependency
 * looks up matching metadata in the repository's index.json files and returns the list of
 * directories that should be passed as `-H:ConfigurationFileDirectories=` to native-image.
 *
 * @see <a href="https://github.com/oracle/graalvm-reachability-metadata">oracle/graalvm-reachability-metadata</a>
 */
@Suppress("LongParameterList")
public fun resolveMetadataRepositoryFromArtifacts(
    zipFile: File,
    version: String,
    excludedModules: Set<String>,
    moduleToConfigVersion: Map<String, String>,
    artifacts: List<ArtifactCoordinates>,
    outputDir: File,
    logger: NucleusLogger,
): List<File> {
    val repoDir =
        extractRepository(zipFile, version, outputDir, logger)
            ?: return emptyList()

    val resolvedDirs = mutableListOf<File>()

    for (artifact in artifacts) {
        val coordinates = "${artifact.group}:${artifact.name}"

        if (coordinates in excludedModules) {
            logger.debug("Skipping excluded module: $coordinates")
            continue
        }

        val metadataDir =
            findMetadataForDependency(
                repoDir = repoDir,
                group = artifact.group,
                name = artifact.name,
                version = moduleToConfigVersion[coordinates] ?: artifact.version,
                logger = logger,
            )

        if (metadataDir != null) {
            resolvedDirs.add(metadataDir)
            logger.info("Resolved metadata repository config for $coordinates -> $metadataDir")
        }
    }

    return resolvedDirs
}

/**
 * Extracts the metadata repository ZIP to [outputDir].
 * Returns the root directory of the extracted repository, or null on failure.
 */
@Suppress("TooGenericExceptionCaught") // Any extraction failure degrades to "no repository metadata"
private fun extractRepository(
    zipFile: File,
    version: String,
    outputDir: File,
    logger: NucleusLogger,
): File? {
    val extractedMarker = File(outputDir, ".extracted-$version")

    // Skip if already extracted for this version
    if (extractedMarker.exists()) {
        logger.debug("Metadata repository v$version already extracted at $outputDir")
        return outputDir
    }

    // Clean previous extraction
    if (outputDir.exists()) outputDir.deleteRecursively()
    outputDir.mkdirs()

    try {
        unzip(zipFile, outputDir)
    } catch (e: Exception) {
        logger.warn("Failed to extract metadata repository ZIP: ${e.message}")
        return null
    }

    extractedMarker.writeText(version)
    return outputDir
}

private fun unzip(
    zipFile: File,
    outputDir: File,
) {
    ZipFile(zipFile).use { zip ->
        for (entry in zip.entries()) {
            if (entry.isDirectory) continue
            val targetFile = File(outputDir, entry.name)
            targetFile.parentFile.mkdirs()
            zip.getInputStream(entry).use { input ->
                targetFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        }
    }
}

/**
 * Finds metadata directory for a specific dependency in the extracted repository.
 *
 * Repository structure:
 * ```
 * <groupId>/
 *   <artifactId>/
 *     index.json
 *     <version>/
 *       reflect-config.json, jni-config.json, resource-config.json, etc.
 * ```
 */
private fun findMetadataForDependency(
    repoDir: File,
    group: String,
    name: String,
    version: String,
    logger: NucleusLogger,
): File? {
    val moduleDir = File(repoDir, "$group/$name")
    val indexFile = File(moduleDir, "index.json")

    if (!indexFile.exists()) return null

    // A malformed index.json (IllegalArgumentException, I/O error) skips the module.
    @Suppress("UNCHECKED_CAST", "TooGenericExceptionCaught")
    val indexEntries =
        try {
            CoreJson.parse(indexFile.readText()) as? List<Map<String, Any?>>
        } catch (e: Exception) {
            logger.debug("Failed to parse index.json for $group:$name: ${e.message}")
            return null
        } ?: return null

    val metadataVersion =
        findMatchingMetadataVersion(indexEntries, version)
            ?: return null

    val metadataDir = File(moduleDir, metadataVersion)
    return if (metadataDir.exists() && metadataDir.isDirectory) metadataDir else null
}

/**
 * Finds the metadata version directory that matches the given dependency version.
 *
 * Each index.json entry has:
 * - "latest": boolean
 * - "metadata-version": string — subdirectory name
 * - "tested-versions": list<string>
 */
@Suppress("UNCHECKED_CAST")
private fun findMatchingMetadataVersion(
    indexEntries: List<Map<String, Any?>>,
    version: String,
): String? {
    // First, look for an exact match in tested-versions
    for (entry in indexEntries) {
        val testedVersions = entry["tested-versions"] as? List<String> ?: continue
        if (version in testedVersions) {
            return entry["metadata-version"] as? String
        }
    }

    // Fall back to the "latest" entry
    for (entry in indexEntries) {
        if (entry["latest"] == true) {
            return entry["metadata-version"] as? String
        }
    }

    // Last resort: use the first entry
    return indexEntries.firstOrNull()?.get("metadata-version") as? String
}
