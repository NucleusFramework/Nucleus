package dev.nucleusframework.desktop.application.internal

import java.io.File
import java.util.zip.ZipFile

private const val COORDINATE_PARTS = 3

/** Parses `group:artifact:version` strings; malformed entries are skipped. */
internal fun parseArtifactCoordinateStrings(values: Collection<String>): List<ArtifactCoordinates> =
    values.mapNotNull { value ->
        val parts = value.trim().split(':')
        if (parts.size >= COORDINATE_PARTS && parts.take(COORDINATE_PARTS).none { it.isBlank() }) {
            ArtifactCoordinates(group = parts[0], name = parts[1], version = parts[2])
        } else {
            null
        }
    }

/**
 * Coordinates of [files] as `group:artifact:version`: from Gradle / Maven cache paths or embedded
 * `pom.properties` first; otherwise, from a `<artifact>-<version>.jar` file name whose artifact
 * exists under exactly one group of the metadata repository [repositoryZip] (an artifact found
 * under several groups is skipped rather than guessed). Covers runtime JARs copied out of the
 * dependency caches, such as Spring-Boot-style executable JARs (`BOOT-INF/lib`).
 */
internal fun inferArtifactCoordinates(
    files: Collection<File>,
    repositoryZip: File?,
): List<String> {
    val groupsByArtifact by lazy { repositoryGroupsByArtifact(repositoryZip) }
    val result = linkedMapOf<String, ArtifactCoordinates>()
    files
        .filter { it.isFile && it.name.endsWith(".jar") }
        .flatMap { file -> knownCoordinates(file).ifEmpty { listOfNotNull(fromFileName(file, groupsByArtifact)) } }
        .forEach { coord -> result.putIfAbsent("${coord.group}:${coord.name}", coord) }
    return result.values.map { "${it.group}:${it.name}:${it.version}" }
}

private fun knownCoordinates(file: File): List<ArtifactCoordinates> =
    (parseGradleCacheCoordinates(file) ?: parseMavenLocalCoordinates(file))?.let(::listOf)
        ?: readPomPropertiesCoordinates(file)

/** `kotlinx-datetime-jvm-0.7.1.jar`: the version starts at the first `-<digit>`. */
private fun fromFileName(
    file: File,
    groupsByArtifact: Map<String, Set<String>>,
): ArtifactCoordinates? {
    val base = file.name.removeSuffix(".jar")
    val index = (1 until base.length).firstOrNull { base[it - 1] == '-' && base[it].isDigit() } ?: return null
    val artifact = base.substring(0, index - 1)
    val group = groupsByArtifact[artifact]?.singleOrNull() ?: return null
    return ArtifactCoordinates(group = group, name = artifact, version = base.substring(index))
}

/** Repository layout `<group>/<artifact>/index.json`: artifact to the groups that publish it. */
private fun repositoryGroupsByArtifact(repositoryZip: File?): Map<String, Set<String>> {
    if (repositoryZip == null || !repositoryZip.isFile) return emptyMap()
    val groups = HashMap<String, MutableSet<String>>()
    runCatching {
        ZipFile(repositoryZip).use { zip ->
            for (entry in zip.entries()) {
                val parts = entry.name.split('/')
                if (parts.size == COORDINATE_PARTS && parts[2] == "index.json") {
                    groups.getOrPut(parts[1]) { HashSet() } += parts[0]
                }
            }
        }
    }
    return groups
}
