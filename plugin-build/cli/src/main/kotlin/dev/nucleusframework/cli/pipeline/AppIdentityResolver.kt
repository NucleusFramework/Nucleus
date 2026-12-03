package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.DistributionsConfig
import dev.nucleusframework.cli.config.GraalvmConfig
import dev.nucleusframework.cli.config.NucleusConfig
import dev.nucleusframework.cli.core.FileUtils
import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.cli.core.NucleusCliException
import dev.nucleusframework.cli.core.OsUtils
import java.io.File
import java.util.Locale

/**
 * Shared resolution helpers for application identity, platform-layered `appResourcesDir` staging,
 * and GraalVM metadata/resource paths across all CLI engines.
 */
internal object AppIdentityResolver {
    /** Resolves the effective package name for the current host OS. */
    fun resolvePackageName(
        dist: DistributionsConfig,
        fallback: String = "app",
    ): String =
        when (OsUtils.currentOs) {
            HostOs.Linux -> dist.linux.packageName
            HostOs.MacOS -> dist.macOS.packageName
            HostOs.Windows -> null
        }?.takeIf { it.isNotBlank() }
            ?: dist.packageName?.takeIf { it.isNotBlank() }
            ?: dist.appName?.let(FileUtils::sanitizeFileName)
            ?: fallback

    /** Resolves the primary executable name for [dist] on the current host OS. */
    fun resolveExecutableName(
        dist: DistributionsConfig,
        packageName: String = resolvePackageName(dist),
    ): String =
        if (OsUtils.currentOs == HostOs.Linux) {
            FileUtils.sanitizeFileName(dist.linux.packageName ?: packageName).lowercase(Locale.ROOT)
        } else {
            packageName
        }

    /** Resolves the GraalVM native binary image name. */
    fun resolveGraalvmImageName(config: NucleusConfig): String =
        config.application.graalvm.imageName?.takeIf { it.isNotBlank() }
            ?: resolvePackageName(config.application.nativeDistributions)

    /** Resolves the effective application identifier across macOS, Linux, and fallback name. */
    fun resolveAppId(
        dist: DistributionsConfig,
        fallbackName: String,
    ): String =
        dist.macOS.bundleID?.takeIf { it.isNotBlank() }
            ?: dist.linux.flathub.appId?.takeIf { it.isNotBlank() }
            ?: dist.linux.flatpak.appId?.takeIf { it.isNotBlank() }
            ?: fallbackName

    /**
     * Stages `build.appResourcesDir` into [targetDir], merging `common/`, `<os>/`, and `<os>-<arch>/`
     * subdirectories when present or copying the directory flat otherwise.
     */
    fun stageLayeredAppResources(
        appResourcesDir: String?,
        baseDir: File,
        targetDir: File,
        failIfMissing: Boolean,
    ) {
        if (appResourcesDir.isNullOrBlank()) return
        val root = FileUtils.resolvePath(baseDir, appResourcesDir)
        if (!root.isDirectory) {
            if (failIfMissing) {
                throw NucleusCliException("Configured build.appResourcesDir does not exist: ${root.absolutePath}")
            }
            return
        }
        targetDir.mkdirs()
        val osId = OsUtils.currentOs.id
        val archId = OsUtils.currentArch.id
        val layeredSubdirs = listOf("common", osId, "$osId-$archId")
        val hasLayeredDirs = layeredSubdirs.any { root.resolve(it).isDirectory }
        if (hasLayeredDirs) {
            for (layer in layeredSubdirs) {
                val src = root.resolve(layer)
                if (src.isDirectory) FileUtils.copyTree(src, targetDir)
            }
        } else {
            FileUtils.copyTree(root, targetDir)
        }
    }

    /**
     * Resolves the user GraalVM metadata directory (explicit override, config `metadataDir`,
     * or `<baseDir>/graalvm`), returning `null` if it does not exist on disk.
     */
    fun resolveGraalvmMetadataDir(
        gcfg: GraalvmConfig,
        baseDir: File,
        override: String? = null,
    ): File? = resolveGraalvmTargetMetadataDir(gcfg, baseDir, override).takeIf { it.isDirectory }

    /**
     * Resolves the target GraalVM metadata directory (explicit override, config `metadataDir`,
     * or `<baseDir>/graalvm`) without requiring it to exist yet.
     */
    fun resolveGraalvmTargetMetadataDir(
        gcfg: GraalvmConfig,
        baseDir: File,
        override: String? = null,
    ): File =
        override?.let { FileUtils.resolvePath(baseDir, it) }
            ?: gcfg.metadataDir?.let { FileUtils.resolvePath(baseDir, it) }
            ?: baseDir.resolve("graalvm")

    /** Resolves `build.projectResourceDirs` relative to [baseDir]. */
    fun resolveProjectResourceDirs(
        config: NucleusConfig,
        baseDir: File,
    ): List<File> = config.build.projectResourceDirs.map { FileUtils.resolvePath(baseDir, it) }
}
