package dev.nucleusframework.cli.toolchains

import dev.nucleusframework.cli.config.GraalvmDistribution
import dev.nucleusframework.cli.config.GraalvmToolchainConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.CoreBridge
import dev.nucleusframework.cli.core.NucleusCliException
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.desktop.application.internal.GraalvmToolchainProvisioner
import dev.nucleusframework.desktop.application.internal.GraalvmToolchainRequest
import dev.nucleusframework.desktop.application.internal.graalvmVersionOf
import dev.nucleusframework.desktop.application.internal.isOracleGraalvmInstallation
import java.io.File

/** Resolved GraalVM installation together with distribution and version metadata. */
data class GraalvmInstallation(
    val home: File,
    val nativeImage: File,
    val isOracle: Boolean,
    val graalvmVersion: String?,
)

/**
 * Resolves a GraalVM installation (`toolchain.home`, `GRAALVM_HOME`, local `~/.nucleus/graalvm` or
 * `~/.gradle/nucleus/graalvm` caches, or auto-provisioned via `:core`'s [GraalvmToolchainProvisioner]
 * supporting GraalVM CE, Oracle GraalVM, innovation/LTS channels, and macOS Intel Liberica NIK).
 */
internal object GraalvmProvisioner {
    private const val SEARCH_MAX_DEPTH = 4

    /** Resolves or auto-provisions the GraalVM toolchain described by [config]. */
    fun resolve(
        config: GraalvmToolchainConfig,
        logger: CliLogger,
        runner: ProcessRunner,
    ): GraalvmInstallation {
        // 1. Explicit toolchain.home
        config.home?.takeIf { it.isNotBlank() }?.let { explicit ->
            return inspectOrThrow(File(explicit))
        }

        // 2. When autoDownload is disabled (e.g. `doctor`), only probe GRAALVM_HOME & local caches.
        if (!config.autoDownload) {
            probeLocalWithoutDownload(config, logger)?.let { return it }
            throw NucleusCliException(
                "No GraalVM installation found (set GRAALVM_HOME or enable graalvm.toolchain.autoDownload)",
            )
        }

        // 3. Reuse an already-cached Gradle Nucleus GraalVM toolchain when present and matching.
        findCached(config, listOf(CachePaths.gradleNucleusDir.resolve("graalvm")))?.let { cached ->
            if (System.getenv("GRAALVM_HOME").isNullOrBlank()) {
                logger.debug("Reusing cached GraalVM at ${cached.home.absolutePath}")
                return cached
            }
        }

        // 4. Delegate GRAALVM_HOME + cache + download/verify/extract to :core's GraalvmToolchainProvisioner.
        val resolvedVersion =
            config.version?.takeIf { it.isNotBlank() }
                ?: CoreBridge.toCoreGraalvmChannel(config.channel).defaultVersion
        val home =
            GraalvmToolchainProvisioner.provision(
                request =
                    GraalvmToolchainRequest(
                        distribution = CoreBridge.toCoreGraalvmDistribution(config.distribution),
                        version = resolvedVersion,
                        os = CoreBridge.toCoreOs(OsUtils.currentOs),
                        arch = CoreBridge.toCoreArch(OsUtils.currentArch),
                        macosIntelFallback = true,
                        installBaseDir = CachePaths.graalvmDir(config.installDir),
                    ),
                exec = CoreBridge.asCoreExec(runner),
                logger = logger,
            )
        return inspectOrThrow(home)
    }

    /** Inspects [home] and returns a [GraalvmInstallation] if `bin/native-image` exists. */
    fun inspectOrNull(home: File): GraalvmInstallation? {
        val resolved = home.resolve("Contents/Home").takeIf { it.isDirectory } ?: home
        val niBin = GraalvmToolchainProvisioner.nativeImageExecutable(resolved) ?: return null
        return GraalvmInstallation(
            home = resolved,
            nativeImage = niBin,
            isOracle = isOracleGraalvmInstallation(resolved),
            graalvmVersion = graalvmVersionOf(resolved),
        )
    }

    private fun inspectOrThrow(home: File): GraalvmInstallation =
        inspectOrNull(home)
            ?: throw NucleusCliException("Invalid GraalVM home (missing bin/native-image): ${home.absolutePath}")

    private fun probeLocalWithoutDownload(
        config: GraalvmToolchainConfig,
        logger: CliLogger,
    ): GraalvmInstallation? {
        val wantsOracle = config.distribution == GraalvmDistribution.Oracle
        System.getenv("GRAALVM_HOME")?.takeIf { it.isNotBlank() }?.let { envHome ->
            val inst = inspectOrNull(File(envHome))
            if (inst != null) {
                if (inst.isOracle == wantsOracle) {
                    logger.debug("Using GRAALVM_HOME at ${inst.home.absolutePath}")
                    return inst
                }
                logger.warn(
                    "Ignoring GRAALVM_HOME at ${inst.home.absolutePath}: distribution mismatch " +
                        "(expected ${config.distribution.id})",
                )
            }
        }
        val roots =
            listOf(
                CachePaths.graalvmDir(config.installDir),
                CachePaths.gradleNucleusDir.resolve("graalvm"),
            )
        return findCached(config, roots)
    }

    private fun findCached(
        config: GraalvmToolchainConfig,
        roots: List<File>,
    ): GraalvmInstallation? {
        val wantsOracle = config.distribution == GraalvmDistribution.Oracle
        for (root in roots) {
            if (!root.isDirectory) continue
            val match =
                root
                    .walkTopDown()
                    .maxDepth(SEARCH_MAX_DEPTH)
                    .mapNotNull { dir -> if (dir.isDirectory) inspectOrNull(dir) else null }
                    .firstOrNull { it.isOracle == wantsOracle }
            if (match != null) return match
        }
        return null
    }
}
