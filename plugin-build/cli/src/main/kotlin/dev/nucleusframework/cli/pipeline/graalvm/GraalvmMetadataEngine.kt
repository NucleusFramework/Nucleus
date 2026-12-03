package dev.nucleusframework.cli.pipeline.graalvm

import dev.nucleusframework.cli.config.GraalvmConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.EmbeddedResources
import dev.nucleusframework.cli.core.FileUtils
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.cli.toolchains.CachePaths
import dev.nucleusframework.cli.toolchains.HttpDownloader
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.Properties
import java.util.jar.JarFile
import java.util.zip.ZipFile

private const val MAX_PREFIX_DEPTH = 4
private val prettyJson = Json { prettyPrint = true }
private val lenientJson = Json { ignoreUnknownKeys = true }

private val HEADLESS_SKIPPED_L1 =
    setOf(
        "compose-ui.json",
        "compose-mediaplayer.json",
        "compose-webview-wry.json",
        "composetray.json",
        "filekit.json",
        "jdk-awt.json",
        "jdk-fonts.json",
        "jdk-graphics2d.json",
        "knotify.json",
        "skia-skiko.json",
    )

private val L1_CLASS_TRIGGERS =
    mapOf(
        "android-compat.json" to "android/",
        "androidx-sqlite-bundled.json" to "androidx/sqlite/",
        "coil.json" to "coil3/",
        "compose-mediaplayer.json" to "chaintech/",
        "compose-ui.json" to "androidx/compose/ui/",
        "compose-webview-wry.json" to "dev/datlag/",
        "composetray.json" to "com/kdroid/composetray/",
        "dbus-java.json" to "org/freedesktop/dbus/",
        "filekit.json" to "io/github/vinceglb/filekit/",
        "intellij-compat.json" to "com/intellij/",
        "jna.json" to "com/sun/jna/",
        "jna-platform-win32.json" to "com/sun/jna/platform/win32/",
        "knotify.json" to "com/kdroid/",
        "kotlin-coroutines.json" to "kotlinx/coroutines/",
        "kotlinx-io.json" to "kotlinx/io/",
        "ktor.json" to "io/ktor/",
        "platformtools.json" to "io/github/kdroidfilter/",
        "sentry.json" to "io/sentry/",
        "skia-skiko.json" to "org/jetbrains/skia/",
        "slf4j.json" to "org/slf4j/",
        "sqlite-jdbc.json" to "org/sqlite/",
    )

private val ALWAYS_INCLUDED_JDK_L1 =
    setOf("jdk-core.json", "jdk-crypto.json", "jdk-management.json", "jdk-text-resources.json", "jdk-xml.json")
private val GUI_JDK_L1 = setOf("jdk-awt.json", "jdk-fonts.json", "jdk-graphics2d.json")

/** Collected directories of GraalVM reachability metadata ready for `-H:ConfigurationFileDirectories=`. */
data class GraalvmMetadataBundle(
    val configDirs: List<File>,
    val l1Files: Int,
    val l2MatchedLibraries: Int,
    val staticReflectionTypes: Int,
    val staticJniTypes: Int,
    val staticBundles: Int,
    val projectResourceCount: Int,
)

/**
 * Prepares the full 3-level GraalVM reachability metadata stack matching the Nucleus Gradle plugin:
 * - **L1 (Library metadata)**: Embedded Nucleus curated JSONs filtered by classpath presence & `headless`.
 * - **L2 (Oracle Metadata Repository)**: Auto-downloaded zip matched against `META-INF/maven/.../pom.properties`.
 * - **L3 (Platform metadata)**: Embedded OS-specific AWT/Skiko metadata (skipped when `headless = true`).
 * - **Static ASM Bytecode Analysis**: Detects `Class.forName`, `ServiceLoader.load`, `native` JNI classes,
 *   `ResourceBundle.getBundle`, and `META-INF/services/` providers across the classpath.
 * - **Project Resources**: Emits `resources` globs for `build.projectResourceDirs` when `autoIncludeResources` is on.
 */
internal object GraalvmMetadataEngine {
    internal data class StaticAnalysisStats(
        val reflectionTypes: Int,
        val jniTypes: Int,
        val bundles: Int,
    )

    /** Builds all metadata directories under [workDir] and returns a [GraalvmMetadataBundle]. */
    fun prepareAll(
        config: GraalvmConfig,
        jars: List<File>,
        projectResourceDirs: List<File>,
        userMetadataDir: File?,
        workDir: File,
        logger: CliLogger,
    ): GraalvmMetadataBundle {
        FileUtils.cleanDir(workDir)
        val configDirs = mutableListOf<File>()
        val classpathEntries = collectClassPrefixes(jars)

        val l1Dir = workDir.resolve("l1-library")
        val l1Count = writeL1Metadata(l1Dir, config.headless, classpathEntries)
        if (l1Count > 0) configDirs += l1Dir

        val l2Dir = workDir.resolve("l2-oracle-repo")
        val l2Dirs =
            if (config.metadataRepository.enabled) {
                resolveOracleRepository(config, jars, l2Dir, logger)
            } else {
                emptyList()
            }
        configDirs += l2Dirs

        if (!config.headless) {
            val l3Dir = workDir.resolve("l3-platform").apply { mkdirs() }
            val platformRes = EmbeddedResources.platformGraalvmMetadataFor(OsUtils.currentOs)
            EmbeddedResources.extractTo(platformRes, l3Dir.resolve("reachability-metadata.json"))
            configDirs += l3Dir
        }

        val staticDir = workDir.resolve("static-analysis")
        val staticStats = analyzeBytecode(jars, staticDir)
        configDirs += staticDir

        var resourceCount = 0
        if (config.autoIncludeResources && projectResourceDirs.isNotEmpty()) {
            val resDir = workDir.resolve("project-resources")
            resourceCount = writeProjectResourceMetadata(projectResourceDirs, resDir)
            if (resourceCount > 0) configDirs += resDir
        }

        if (userMetadataDir != null && userMetadataDir.isDirectory) {
            configDirs += userMetadataDir
        }

        logger.lifecycle(
            "GraalVM metadata ready: L1=$l1Count, L2=${l2Dirs.size}, " +
                "static(reflect=${staticStats.reflectionTypes}, jni=${staticStats.jniTypes}, " +
                "bundles=${staticStats.bundles}), resources=$resourceCount",
        )
        return GraalvmMetadataBundle(
            configDirs = configDirs,
            l1Files = l1Count,
            l2MatchedLibraries = l2Dirs.size,
            staticReflectionTypes = staticStats.reflectionTypes,
            staticJniTypes = staticStats.jniTypes,
            staticBundles = staticStats.bundles,
            projectResourceCount = resourceCount,
        )
    }

    /** Performs ASM static bytecode analysis on [jars] and emits `reachability-metadata.json` in [outputDir]. */
    internal fun analyzeBytecode(
        jars: List<File>,
        outputDir: File,
    ): StaticAnalysisStats = GraalvmStaticAnalyzer.analyze(jars, outputDir)

    /** Merges multiple `reachability-metadata.json` payloads by concatenating top-level arrays. */
    internal fun mergeReachabilityJsons(jsonStrings: List<String>): JsonObject {
        val buckets = linkedMapOf<String, MutableList<JsonElement>>()
        for (raw in jsonStrings) {
            val obj = runCatching { lenientJson.parseToJsonElement(raw).jsonObject }.getOrNull() ?: continue
            for ((key, value) in obj) {
                if (value is JsonArray) {
                    buckets.getOrPut(key) { mutableListOf() }.addAll(value)
                }
            }
        }
        return JsonObject(
            buckets.mapValues { (_, list) ->
                JsonArray(list.distinctBy { it.toString() })
            },
        )
    }
}

private fun collectClassPrefixes(jars: List<File>): Set<String> {
    val prefixes = HashSet<String>()
    for (jar in jars) {
        if (!jar.isFile) continue
        runCatching {
            JarFile(jar).use { jf ->
                for (entry in jf.entries()) {
                    val name = entry.name
                    if (!name.endsWith(".class")) continue
                    val parts = name.split('/')
                    val maxDepth = minOf(MAX_PREFIX_DEPTH, parts.size - 1)
                    for (depth in 1..maxDepth) {
                        prefixes += parts.take(depth).joinToString("/", postfix = "/")
                    }
                }
            }
        }
    }
    return prefixes
}

private fun writeL1Metadata(
    outputDir: File,
    headless: Boolean,
    classPrefixes: Set<String>,
): Int {
    val index =
        EmbeddedResources
            .readText(EmbeddedResources.GRAALVM_LIBRARY_INDEX)
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()

    val selected =
        index.filter { fileName ->
            when {
                headless && fileName in HEADLESS_SKIPPED_L1 -> false
                fileName in ALWAYS_INCLUDED_JDK_L1 -> true
                !headless && fileName in GUI_JDK_L1 -> true
                else -> {
                    val trigger = L1_CLASS_TRIGGERS[fileName]
                    trigger != null && classPrefixes.any { it.startsWith(trigger) || trigger.startsWith(it) }
                }
            }
        }
    if (selected.isEmpty()) return 0

    val rawJsons = selected.map { EmbeddedResources.readText("nucleus/graalvm/library-metadata/$it") }
    val merged = GraalvmMetadataEngine.mergeReachabilityJsons(rawJsons)
    outputDir.mkdirs()
    outputDir
        .resolve("reachability-metadata.json")
        .writeText(prettyJson.encodeToString(JsonObject.serializer(), merged))
    return selected.size
}

private fun resolveOracleRepository(
    config: GraalvmConfig,
    jars: List<File>,
    outputDir: File,
    logger: CliLogger,
): List<File> {
    val zipFile = resolveOracleRepoZip(config, logger) ?: return emptyList()
    val coords = discoverMavenCoords(jars)
    if (coords.isEmpty()) return emptyList()

    val extractedDirs = mutableListOf<File>()
    runCatching {
        ZipFile(zipFile).use { zip ->
            for ((moduleKey, version) in coords) {
                extractRepoModule(zip, moduleKey, version, outputDir)?.let(extractedDirs::add)
            }
        }
    }.onFailure { err ->
        logger.warn("Failed to read Oracle metadata repository zip: ${err.message}")
    }
    return extractedDirs
}

private fun resolveOracleRepoZip(
    config: GraalvmConfig,
    logger: CliLogger,
): File? {
    val repoCfg = config.metadataRepository
    val local = repoCfg.localZip?.takeIf { it.isNotBlank() }?.let(::File)
    if (local != null) return local.takeIf { it.isFile }
    val cached =
        CachePaths
            .metadataRepoDir(repoCfg.version)
            .resolve("graalvm-reachability-metadata-${repoCfg.version}.zip")
    if (!cached.isFile) {
        val url =
            "https://github.com/oracle/graalvm-reachability-metadata/releases/download/" +
                "${repoCfg.version}/graalvm-reachability-metadata-${repoCfg.version}.zip"
        runCatching {
            logger.lifecycle("Downloading Oracle GraalVM metadata repository v${repoCfg.version}...")
            HttpDownloader.downloadFile(url, cached, logger)
        }.onFailure { err ->
            logger.warn("Could not download Oracle metadata repository (${err.message}); continuing without L2")
            return null
        }
    }
    return cached.takeIf { it.isFile }
}

private fun extractRepoModule(
    zip: ZipFile,
    moduleKey: String,
    version: String,
    outputDir: File,
): File? {
    val indexEntry = zip.getEntry("$moduleKey/index.json") ?: return null
    val indexJson = zip.getInputStream(indexEntry).bufferedReader().use { it.readText() }
    val dirName = matchRepoDirectory(indexJson, version) ?: return null
    val entryPrefix = "$moduleKey/$dirName/"
    val targetDir = outputDir.resolve("${moduleKey.replace('/', '_')}_$dirName")
    var copied = false
    for (entry in zip.entries()) {
        if (!entry.isDirectory && entry.name.startsWith(entryPrefix)) {
            val rel = entry.name.removePrefix(entryPrefix)
            val dst = targetDir.resolve(rel)
            dst.parentFile?.mkdirs()
            zip.getInputStream(entry).use { inp -> dst.outputStream().use { inp.copyTo(it) } }
            copied = true
        }
    }
    return if (copied) targetDir else null
}

private fun discoverMavenCoords(jars: List<File>): Map<String, String> {
    val coords = linkedMapOf<String, String>()
    for (jar in jars) {
        if (!jar.isFile) continue
        runCatching {
            JarFile(jar).use { jf ->
                for (entry in jf.entries()) {
                    if (entry.name.startsWith("META-INF/maven/") && entry.name.endsWith("/pom.properties")) {
                        val props = Properties()
                        jf.getInputStream(entry).use { props.load(it) }
                        val g = props.getProperty("groupId")?.trim()
                        val a = props.getProperty("artifactId")?.trim()
                        val v = props.getProperty("version")?.trim()
                        if (!g.isNullOrEmpty() && !a.isNullOrEmpty() && !v.isNullOrEmpty()) {
                            coords["$g/$a"] = v
                        }
                    }
                }
            }
        }
    }
    return coords
}

private fun matchRepoDirectory(
    indexJson: String,
    version: String,
): String? {
    val arr = runCatching { lenientJson.parseToJsonElement(indexJson).jsonArray }.getOrNull() ?: return null
    val exact =
        arr.firstOrNull { elem ->
            elem.jsonObject["tested-versions"]?.jsonArray?.any { it.jsonPrimitive.content == version } == true
        }
    val chosen =
        exact
            ?: arr.firstOrNull { it.jsonObject["latest"]?.jsonPrimitive?.content == "true" }
            ?: arr.lastOrNull()
    return chosen?.jsonObject?.get("directory")?.jsonPrimitive?.content
}

private fun writeProjectResourceMetadata(
    resourceDirs: List<File>,
    outputDir: File,
): Int {
    val globs = sortedSetOf<String>()
    for (dir in resourceDirs.filter(File::isDirectory)) {
        dir.walkTopDown().filter(File::isFile).forEach { file ->
            val rel = FileUtils.normalizeSlashes(file.relativeTo(dir).path)
            if (!rel.startsWith("META-INF/native-image/") && !rel.endsWith(".class")) {
                globs += rel
            }
        }
    }
    if (globs.isEmpty()) return 0
    val obj =
        buildJsonObject {
            put(
                "resources",
                buildJsonArray {
                    globs.forEach { g -> add(buildJsonObject { put("glob", g) }) }
                },
            )
        }
    outputDir.mkdirs()
    outputDir
        .resolve("reachability-metadata.json")
        .writeText(prettyJson.encodeToString(JsonObject.serializer(), obj))
    return globs.size
}
