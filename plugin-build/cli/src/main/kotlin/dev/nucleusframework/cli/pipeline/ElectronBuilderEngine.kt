package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.DistributionsConfig
import dev.nucleusframework.cli.config.NucleusConfig
import dev.nucleusframework.cli.config.PolkitActionConfig
import dev.nucleusframework.cli.config.PublishMode
import dev.nucleusframework.cli.config.ReleaseChannel
import dev.nucleusframework.cli.config.TargetFormat
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.CoreBridge
import dev.nucleusframework.cli.core.FileUtils
import dev.nucleusframework.cli.core.HostArch
import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.cliFail
import dev.nucleusframework.cli.toolchains.CachePaths
import dev.nucleusframework.cli.toolchains.NodeProvisioner
import dev.nucleusframework.cli.toolchains.NodeToolchain
import dev.nucleusframework.desktop.application.internal.LinuxPolkitActions
import dev.nucleusframework.desktop.application.internal.electronbuilder.ElectronBuilderInvocation
import dev.nucleusframework.desktop.application.internal.electronbuilder.ElectronBuilderToolManager
import dev.nucleusframework.desktop.application.internal.updateExecutableTypeInAppImage
import java.io.File
import java.util.Locale

/** Input parameters for [ElectronBuilderEngine.packageFormat]. */
internal data class PackageFormatRequest(
    val config: NucleusConfig,
    val baseDir: File,
    val appImageRoot: File,
    val outputDir: File,
    val targetFormat: TargetFormat,
    val publishOverride: PublishMode?,
)

/** Output returned by [ElectronBuilderEngine.packageFormat]. */
data class PackagedFormatResult(
    val format: TargetFormat,
    val outputDir: File,
    val artifacts: List<File>,
)

/**
 * Orchestrates `electron-builder` packaging for any of the 17 distributable [TargetFormat]s:
 * prepares an isolated copy of the app-image, writes `ExecutableType` markers, Linux launcher
 * aliases, Polkit `.policy` actions & lifecycle scripts, Flathub `share/` metadata (for `tar.gz`),
 * Linux icon sets, Windows AppX assets, runs pinned `electron-builder --prepackaged` via `:core`'s
 * [ElectronBuilderToolManager], performs post-processing (DEB XZ recompression, Linux GPG signing),
 * cleans build temporaries, and generates `latest-*.yml` auto-update manifests.
 */
internal object ElectronBuilderEngine {
    /** Packages [PackageFormatRequest.appImageRoot] into [PackageFormatRequest.outputDir]. */
    fun packageFormat(
        request: PackageFormatRequest,
        logger: CliLogger,
        runner: ProcessRunner,
    ): PackagedFormatResult {
        val targetFormat = request.targetFormat
        if (!targetFormat.isCompatibleWithCurrentOs) {
            cliFail(
                "Target format '${targetFormat.id}' is for ${targetFormat.targetOs} " +
                    "and cannot be built on ${OsUtils.currentOs}",
            )
        }
        val dist = request.config.application.nativeDistributions
        val outputDir = request.outputDir
        val packageName = AppIdentityResolver.resolvePackageName(dist)
        val executableName = AppIdentityResolver.resolveExecutableName(dist, packageName)
        val sourceAppDir = locateAppDir(request.appImageRoot, packageName, dist.macOS.bundleName)

        outputDir.mkdirs()
        UpdateFeedEngine.deleteManifests(outputDir)

        val workingAppDir =
            ElectronBuilderPlatformHelpers.stageWorkingAppDir(
                request = request,
                sourceAppDir = sourceAppDir,
                packageName = packageName,
                executableName = executableName,
                logger = logger,
            )

        val node = NodeProvisioner.resolveNode(dist.nodeJs, logger, runner)
        val linuxIconDir = ElectronBuilderPlatformHelpers.prepareLinuxIconSet(dist, request.baseDir, outputDir)
        val windowsIcon = ElectronBuilderPlatformHelpers.resolveWindowsIcon(dist, request.baseDir, outputDir)
        val (afterInstall, afterRemove) =
            ElectronBuilderPlatformHelpers.prepareLinuxScripts(dist, request.baseDir, outputDir, targetFormat)
        val appxManifest =
            ElectronBuilderPlatformHelpers.prepareAppXAssets(
                dist,
                request.baseDir,
                outputDir,
                targetFormat,
                windowsIcon,
            )

        val ebConfigFile = outputDir.resolve("electron-builder-nucleus.yml")
        val ebConfig =
            ElectronBuilderConfigGenerator.generate(
                ElectronBuilderConfigContext(
                    dist = dist,
                    baseDir = request.baseDir,
                    targetFormat = targetFormat,
                    targetArch = OsUtils.currentArch,
                    executableName = executableName,
                    macBundleName = dist.macOS.bundleName,
                    startupWMClass = dist.linux.startupWMClass ?: packageName,
                    linuxIconOverride = linuxIconDir,
                    windowsIconOverride = windowsIcon,
                    linuxAfterInstall = afterInstall,
                    linuxAfterRemove = afterRemove,
                    appxManifestTemplate = appxManifest,
                ),
            )
        ebConfigFile.writeText(ebConfig)
        writePackageJson(outputDir, dist, executableName)

        logger.lifecycle("Packaging ${targetFormat.id} via electron-builder into ${outputDir.absolutePath}")
        ElectronBuilderToolManager(CoreBridge.asCoreExec(runner), logger).invoke(
            ElectronBuilderInvocation(
                configFile = ebConfigFile,
                prepackagedDir = workingAppDir,
                outputDir = outputDir,
                targets = buildElectronBuilderTargets(targetFormat),
                node = node.node,
                npm = node.npm,
                toolDir = CachePaths.electronBuilderDir(ElectronBuilderToolManager.ELECTRON_BUILDER_VERSION),
                environment = buildEnvironment(node, outputDir),
                publishFlag = (request.publishOverride ?: dist.publish.publishMode).id,
            ),
        )

        if (targetFormat == TargetFormat.Deb) {
            ElectronBuilderPlatformHelpers.recompressDebWithXz(outputDir, logger, runner)
        }
        ElectronBuilderPlatformHelpers.signLinuxArtifacts(
            outputDir = outputDir,
            dist = dist,
            baseDir = request.baseDir,
            format = targetFormat,
            logger = logger,
            runner = runner,
        )

        cleanupTemporaries(outputDir, ebConfigFile, afterInstall, afterRemove)
        generateUpdateYmlIfNeeded(outputDir, dist, targetFormat, logger)

        val artifacts = listPackagedArtifacts(outputDir)
        logger.lifecycle("Packaged ${targetFormat.id}: ${artifacts.joinToString { it.name }}")
        return PackagedFormatResult(targetFormat, outputDir, artifacts)
    }

    /** Injects `-Dnucleus.executable.type=<type>` into jpackage `.cfg` files or GraalVM marker via `:core`. */
    internal fun injectExecutableType(
        appDir: File,
        format: TargetFormat,
        logger: CliLogger,
        appVersion: String? = null,
    ) = updateExecutableTypeInAppImage(
        appImageDir = appDir,
        targetFormat = CoreBridge.toCoreTargetFormat(format),
        logger = logger,
        appVersion = appVersion,
    )

    /** Renders a Polkit `.policy` XML document with CDATA-wrapped text via `:core` [LinuxPolkitActions]. */
    internal fun renderPolkitXml(action: PolkitActionConfig): String =
        LinuxPolkitActions.policyXml(CoreBridge.toCorePolkitAction(action))
}

private fun buildElectronBuilderTargets(targetFormat: TargetFormat): List<String> {
    val platformFlag =
        when (OsUtils.currentOs) {
            HostOs.Linux -> "--linux"
            HostOs.MacOS -> "--mac"
            HostOs.Windows -> "--win"
        }
    val archFlag = if (OsUtils.currentArch == HostArch.Arm64) "--arm64" else "--x64"
    return listOf(platformFlag, targetFormat.electronBuilderTarget, archFlag)
}

private fun locateAppDir(
    appImageRoot: File,
    packageName: String,
    macBundleName: String?,
): File {
    if (!appImageRoot.isDirectory) {
        cliFail("App image directory not found: ${appImageRoot.absolutePath}")
    }
    if (appImageRoot.resolve("bin").isDirectory || appImageRoot.resolve("Contents").isDirectory) {
        return appImageRoot
    }
    val candidates =
        buildList {
            if (OsUtils.currentOs == HostOs.MacOS) {
                macBundleName?.takeIf { it.isNotBlank() }?.let { add(appImageRoot.resolve("$it.app")) }
                add(appImageRoot.resolve("$packageName.app"))
            }
            add(appImageRoot.resolve(packageName))
        }
    return candidates.firstOrNull { it.isDirectory }
        ?: appImageRoot.listFiles()?.singleOrNull { it.isDirectory }
        ?: cliFail("Could not locate app directory inside ${appImageRoot.absolutePath} (expected '$packageName')")
}

private fun writePackageJson(
    outputDir: File,
    dist: DistributionsConfig,
    executableName: String,
) {
    val npmName =
        executableName
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9._-]"), "-")
            .trim('-')
            .ifBlank { "app" }
    val desc = (dist.description ?: "Packaged desktop application").replace("\"", "\\\"")
    val author = (dist.vendor ?: "Unknown").replace("\"", "\\\"")
    val repoLine =
        dist.publish.github
            .takeIf { it.enabled && !it.owner.isNullOrBlank() && !it.repo.isNullOrBlank() }
            ?.let { ",\n  \"repository\": \"https://github.com/${it.owner}/${it.repo}.git\"" }
            .orEmpty()
    val homepageLine =
        dist.homepage
            ?.takeIf { it.isNotBlank() }
            ?.let { ",\n  \"homepage\": \"${it.replace("\"", "\\\"")}\"" }
            .orEmpty()
    outputDir.resolve("package.json").writeText(
        """
        {
          "name": "$npmName",
          "version": "${dist.packageVersion}",
          "description": "$desc",
          "author": "$author",
          "private": true$homepageLine$repoLine
        }
        """.trimIndent() + "\n",
    )
}

private fun buildEnvironment(
    node: NodeToolchain,
    outputDir: File,
): Map<String, String> =
    buildMap {
        val pathEnv = "${node.node.parentFile.absolutePath}${File.pathSeparator}${System.getenv("PATH").orEmpty()}"
        put("PATH", pathEnv)
        put("CSC_IDENTITY_AUTO_DISCOVERY", "false")
        put("ELECTRON_BUILDER_ALLOW_UNRESOLVED_DEPENDENCIES", "true")
        put("NPM_CONFIG_CACHE", outputDir.resolve(".npm-cache").absolutePath)
    }

private fun generateUpdateYmlIfNeeded(
    outputDir: File,
    dist: DistributionsConfig,
    format: TargetFormat,
    logger: CliLogger,
) {
    val ext = format.updateArtifactExtension ?: return
    val channel =
        when {
            dist.publish.github.enabled -> dist.publish.github.channel
            dist.publish.s3.enabled -> dist.publish.s3.channel
            dist.publish.generic.enabled -> dist.publish.generic.channel
            else -> ReleaseChannel.Latest
        }
    val ymlName = format.updateYmlFilename(channel)
    UpdateFeedEngine.generateIfMissing(outputDir, ymlName, dist.packageVersion, logger, artifactExtension = ext)
}

private fun cleanupTemporaries(
    outputDir: File,
    ebConfigFile: File,
    afterInstall: File?,
    afterRemove: File?,
) {
    for (name in listOf(".app-image", ".npm-cache", ".nucleus-icons", "build")) {
        FileUtils.deleteRecursivelySafe(outputDir.resolve(name))
    }
    ebConfigFile.delete()
    afterInstall?.delete()
    afterRemove?.delete()
    outputDir.resolve("package.json").delete()
    outputDir.resolve("builder-debug.yml").delete()
    outputDir.resolve("builder-effective-config.yaml").delete()
    outputDir.resolve(".nucleus-default-icon.ico").delete()
}

internal fun listPackagedArtifacts(outputDir: File): List<File> =
    outputDir
        .listFiles { f ->
            f.isFile &&
                !f.name.startsWith(".") &&
                f.name != "package.json" &&
                !f.name.endsWith(".yml") &&
                !f.name.endsWith(".yaml") &&
                !f.name.endsWith(".blockmap")
        }?.sortedBy { it.name }
        .orEmpty()
