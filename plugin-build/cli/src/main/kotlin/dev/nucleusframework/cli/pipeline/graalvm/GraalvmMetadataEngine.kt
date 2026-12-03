package dev.nucleusframework.cli.pipeline.graalvm

import dev.nucleusframework.cli.config.GraalvmConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.toolchains.CachePaths
import dev.nucleusframework.cli.toolchains.HttpDownloader
import dev.nucleusframework.desktop.application.internal.analyzer.BytecodeAnalyzer
import dev.nucleusframework.desktop.application.internal.analyzer.buildReachabilityMetadataJson
import dev.nucleusframework.desktop.application.internal.discoverMavenArtifactCoordinates
import dev.nucleusframework.desktop.application.internal.files.cleanDir
import dev.nucleusframework.desktop.application.internal.filterLibraryMetadata
import dev.nucleusframework.desktop.application.internal.generateProjectResourceMetadata
import dev.nucleusframework.desktop.application.internal.resolveMetadataRepositoryFromArtifacts
import dev.nucleusframework.desktop.application.internal.writePlatformMetadata
import dev.nucleusframework.internal.utils.currentOS
import java.io.File

private const val DEFAULT_TARGET_JAVA_VERSION = 25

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
 * Prepares the full 3-level GraalVM reachability metadata stack by delegating every level to the
 * shared `:core` engines (100% parity with the Nucleus Gradle plugin):
 * - **L1 (Library metadata)**: `:core`'s [filterLibraryMetadata] (reads `_meta.matchPackages` & `headless`).
 * - **L2 (Oracle Metadata Repository)**: Auto-downloaded zip resolved via `:core`'s
 *   [discoverMavenArtifactCoordinates] + [resolveMetadataRepositoryFromArtifacts].
 * - **L3 (Platform metadata)**: `:core`'s [writePlatformMetadata] (injects `mainClass` & respects `headless`).
 * - **Static ASM Bytecode Analysis**: `:core`'s full 11-detector `BytecodeAnalyzer` via [GraalvmStaticAnalyzer].
 * - **Project Resources**: `:core`'s [generateProjectResourceMetadata] when `autoIncludeResources` is on.
 */
internal object GraalvmMetadataEngine {
    internal data class StaticAnalysisStats(
        val reflectionTypes: Int,
        val jniTypes: Int,
        val bundles: Int,
    )

    /** Builds all metadata directories under [workDir] and returns a [GraalvmMetadataBundle]. */
    @Suppress("LongParameterList")
    fun prepareAll(
        config: GraalvmConfig,
        jars: List<File>,
        projectResourceDirs: List<File>,
        userMetadataDir: File?,
        workDir: File,
        logger: CliLogger,
        mainClass: String? = null,
    ): GraalvmMetadataBundle {
        cleanDir(workDir)
        val configDirs = mutableListOf<File>()

        val l1Dir = workDir.resolve("l1-library")
        val l1Result =
            filterLibraryMetadata(
                classpathFiles = jars,
                targetJavaVersion = config.javaLanguageVersion,
                headless = config.headless,
                outputDir = l1Dir,
                logger = logger,
            )
        if (l1Result.includedCount > 0) configDirs += l1Dir

        val l2Dir = workDir.resolve("l2-oracle-repo")
        val l2Dirs =
            if (config.metadataRepository.enabled) {
                resolveOracleRepository(config, jars, l2Dir, logger)
            } else {
                emptyList()
            }
        configDirs += l2Dirs

        val l3Dir = workDir.resolve("l3-platform")
        writePlatformMetadata(
            platform = currentOS.id,
            outputDir = l3Dir,
            mainClass = mainClass,
            headless = config.headless,
        )
        if (l3Dir.resolve("reachability-metadata.json").isFile) {
            configDirs += l3Dir
        }

        val staticDir = workDir.resolve("static-analysis")
        val staticStats =
            analyzeBytecode(
                jars = jars,
                outputDir = staticDir,
                detectOrphanProjectClasses = config.detectOrphanProjectClasses,
                reflectionForProjectClasses = config.reflectionForProjectClasses,
                targetJavaVersion = config.javaLanguageVersion,
            )
        configDirs += staticDir

        var resourceCount = 0
        if (config.autoIncludeResources && projectResourceDirs.isNotEmpty()) {
            val resDir = workDir.resolve("project-resources")
            resourceCount = generateProjectResourceMetadata(projectResourceDirs, resDir, logger)
            if (resourceCount > 0) configDirs += resDir
        }

        if (userMetadataDir != null && userMetadataDir.isDirectory) {
            configDirs += userMetadataDir
        }

        logger.lifecycle(
            "GraalVM metadata ready: L1=${l1Result.includedCount}, L2=${l2Dirs.size}, " +
                "static(reflect=${staticStats.reflectionTypes}, jni=${staticStats.jniTypes}, " +
                "bundles=${staticStats.bundles}), resources=$resourceCount",
        )
        return GraalvmMetadataBundle(
            configDirs = configDirs,
            l1Files = l1Result.includedCount,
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
        projectClassDirs: Collection<File> = emptyList(),
        detectOrphanProjectClasses: Boolean = false,
        reflectionForProjectClasses: Boolean = false,
        targetJavaVersion: Int = DEFAULT_TARGET_JAVA_VERSION,
    ): StaticAnalysisStats {
        outputDir.mkdirs()
        val existing = jars.filter { it.exists() }
        if (existing.isEmpty()) {
            outputDir.resolve("reachability-metadata.json").writeText("{}\n")
            return StaticAnalysisStats(0, 0, 0)
        }
        val result =
            BytecodeAnalyzer.analyzeClasspath(
                files = existing,
                projectClassDirs = projectClassDirs,
                detectOrphanProjectClasses = detectOrphanProjectClasses,
                reflectionForProjectClasses = reflectionForProjectClasses,
                targetJavaVersion = targetJavaVersion,
            )
        val reflection = result.allReflectionEntries
        val jni = result.jniEntries
        val resources = result.resourcePatterns
        outputDir.resolve("reachability-metadata.json").writeText(
            buildReachabilityMetadataJson(reflection, jni, resources),
        )
        return StaticAnalysisStats(
            reflectionTypes = reflection.size,
            jniTypes = jni.size,
            bundles = resources.size,
        )
    }
}

private fun resolveOracleRepository(
    config: GraalvmConfig,
    jars: List<File>,
    outputDir: File,
    logger: CliLogger,
): List<File> {
    val zipFile = resolveOracleRepoZip(config, logger) ?: return emptyList()
    val artifacts = discoverMavenArtifactCoordinates(jars)
    if (artifacts.isEmpty()) return emptyList()

    return resolveMetadataRepositoryFromArtifacts(
        zipFile = zipFile,
        version = config.metadataRepository.version,
        excludedModules = emptySet(),
        moduleToConfigVersion = emptyMap(),
        artifacts = artifacts,
        outputDir = outputDir,
        logger = logger,
    )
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
