package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.FlathubArch
import dev.nucleusframework.desktop.application.internal.CoreFlathubGenerator
import java.io.File

/**
 * Inputs for [NucleusPackaging.generateFlathubRepository], generating `<appId>.yml` and optional
 * `flathub.json` for a Flathub submission repository from a local `tar.gz` or remote release URLs.
 */
@ExperimentalNucleusPackagingApi
public data class FlathubRepositoryRequest(
    /**
     * Destination Flathub repository directory (may be an existing git clone; only generated files
     * are written and legacy sidecar files removed).
     */
    val outputDir: File,
    /** Fallback Linux executable name used when `nativeDistributions.linux.packageName` is unset. */
    val fallbackExecutableName: String,
    /** Optional local `tar.gz` archive built with `linux.flathub.enabled = true`. */
    val localArchive: File? = null,
    /** Optional override for `nativeDistributions.linux.flathub.archiveUrl`. */
    val archiveUrlOverride: String? = null,
    /** Target host CPU architecture for [localArchive] (defaults to current host architecture). */
    val targetArch: TargetArch = TargetArch.current(),
    /** Optional override for `nativeDistributions.linux.flathub.version`. */
    val releaseVersionOverride: String? = null,
    /** Optional override for `nativeDistributions.linux.flathub.releaseDate`. */
    val releaseDateOverride: String? = null,
)

@OptIn(ExperimentalNucleusPackagingApi::class)
internal object FlathubStep {
    fun generate(
        config: PackagingConfig,
        request: FlathubRepositoryRequest,
        services: PackagingServices,
    ): File {
        val dist = config.nativeDistributions
        val spec =
            FlathubSpecResolver.resolveSpec(
                dist = dist,
                executableName = request.fallbackExecutableName,
                releaseVersionOverride = request.releaseVersionOverride,
                releaseDateOverride = request.releaseDateOverride,
            ) ?: error("linux.flathub.enabled must be true to generate a Flathub repository")
        val hostArch =
            when (request.targetArch) {
                TargetArch.Arm64 -> FlathubArch.AARCH64
                TargetArch.X64 -> FlathubArch.X86_64
            }
        return CoreFlathubGenerator.generate(
            spec = spec,
            outputDir = request.outputDir,
            localArchive = request.localArchive,
            archiveUrlTemplate = request.archiveUrlOverride ?: dist.linux.flathub.archiveUrl,
            hostArch = hostArch,
            logger = services.logger,
        )
    }
}
