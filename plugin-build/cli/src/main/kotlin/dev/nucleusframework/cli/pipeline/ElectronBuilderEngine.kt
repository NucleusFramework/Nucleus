package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.NucleusConfig
import dev.nucleusframework.packaging.DistributionsConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.CoreBridge
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.cliFail
import dev.nucleusframework.cli.toolchains.CachePaths
import dev.nucleusframework.cli.toolchains.NodeProvisioner
import dev.nucleusframework.cli.toolchains.NodeToolchain
import dev.nucleusframework.desktop.application.dsl.PublishMode
import dev.nucleusframework.desktop.application.dsl.ReleaseChannel
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.UpdateYmlPublish
import dev.nucleusframework.desktop.application.internal.electronbuilder.CoreElectronBuilderPackaging
import dev.nucleusframework.desktop.application.internal.electronbuilder.ElectronBuilderInvocation
import dev.nucleusframework.desktop.application.internal.electronbuilder.ElectronBuilderToolManager
import dev.nucleusframework.desktop.application.internal.files.deleteRecursivelySafe
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import java.io.File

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
 * delegates config rendering, staging, tool invocation, DEB XZ recompression, `package.json`, and
 * update YML generation to `:core`'s [CoreElectronBuilderPackaging] and [ElectronBuilderToolManager].
 */
internal object ElectronBuilderEngine {
    /** Packages [PackageFormatRequest.appImageRoot] into [PackageFormatRequest.outputDir]. */
    fun packageFormat(
        request: PackageFormatRequest,
        logger: CliLogger,
        runner: ProcessRunner,
    ): PackagedFormatResult {
        val targetFormat = request.targetFormat
        if (!targetFormat.isCompatibleWithCurrentOS) {
            cliFail(
                "Target format '${targetFormat.id}' is for ${targetFormat.targetOS} " +
                    "and cannot be built on $currentOS",
            )
        }
        val dist = request.config.application.nativeDistributions
        val outputDir = request.outputDir
        val packageName = AppIdentityResolver.resolvePackageName(dist)
        val executableName = AppIdentityResolver.resolveExecutableName(dist, packageName)
        val sourceAppDir =
            CoreElectronBuilderPackaging.resolveAppImageDir(
                appImageRoot = request.appImageRoot,
                packageName = packageName,
                macBundleName = dist.macOS.bundleName,
            ) ?: cliFail(
                "Could not locate app directory inside ${request.appImageRoot.absolutePath} " +
                    "(expected '$packageName')",
            )

        outputDir.mkdirs()
        UpdateYmlPublish.deleteManifests(outputDir)

        val workingAppDir =
            ElectronBuilderPlatformHelpers.stageWorkingAppDir(
                request = request,
                sourceAppDir = sourceAppDir,
                packageName = packageName,
                executableName = executableName,
                logger = logger,
            )

        val node = NodeProvisioner.resolveNode(dist.nodeJs, logger, runner)
        val (ebConfigFile, afterInstall, afterRemove) =
            stageConfigAndPackageJson(
                request = request,
                packageName = packageName,
                executableName = executableName,
                logger = logger,
            )

        val publishFlag = (request.publishOverride ?: dist.publish.publishMode).id
        logger.lifecycle("Packaging ${targetFormat.id} via electron-builder into ${outputDir.absolutePath}")
        ElectronBuilderToolManager(CoreBridge.asCoreExec(runner), logger).invoke(
            ElectronBuilderInvocation(
                configFile = ebConfigFile,
                prepackagedDir = workingAppDir,
                outputDir = outputDir,
                targets =
                    CoreElectronBuilderPackaging.buildElectronBuilderTargets(
                        targetFormat = targetFormat,
                        includeArchFlag = true,
                    ),
                node = node.node,
                npm = node.npm,
                toolDir = CachePaths.electronBuilderDir(ElectronBuilderToolManager.ELECTRON_BUILDER_VERSION),
                environment = buildEnvironment(node, outputDir),
                publishFlag = publishFlag,
            ),
        )

        if (targetFormat == TargetFormat.Deb) {
            ElectronBuilderPlatformHelpers.recompressDebWithXz(
                outputDir = outputDir,
                compressionLevel = dist.compressionLevel,
                publishFlag = publishFlag,
                logger = logger,
                runner = runner,
            )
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
        CoreElectronBuilderPackaging.generateMissingUpdateYml(
            outputDir = outputDir,
            targetFormat = targetFormat,
            channel = resolveUpdateChannel(dist),
            version = dist.packageVersion ?: "1.0.0",
            logger = logger,
        )

        val artifacts = listPackagedArtifacts(outputDir)
        logger.lifecycle("Packaged ${targetFormat.id}: ${artifacts.joinToString { it.name }}")
        return PackagedFormatResult(targetFormat, outputDir, artifacts)
    }

    private fun stageConfigAndPackageJson(
        request: PackageFormatRequest,
        packageName: String,
        executableName: String,
        logger: CliLogger,
    ): Triple<File, File?, File?> {
        val dist = request.config.application.nativeDistributions
        val outputDir = request.outputDir
        val targetFormat = request.targetFormat
        val linuxIconDir = ElectronBuilderPlatformHelpers.prepareLinuxIconSet(dist, request.baseDir, outputDir, logger)
        val windowsIcon = ElectronBuilderPlatformHelpers.resolveWindowsIcon(dist, request.baseDir, outputDir)
        val (afterInstall, afterRemove) =
            ElectronBuilderPlatformHelpers.prepareLinuxScripts(
                dist = dist,
                baseDir = request.baseDir,
                outputDir = outputDir,
                format = targetFormat,
                logger = logger,
            )
        val appxManifest =
            ElectronBuilderPlatformHelpers.prepareAppXAssets(
                dist = dist,
                baseDir = request.baseDir,
                outputDir = outputDir,
                format = targetFormat,
                windowsIcon = windowsIcon,
                logger = logger,
            )
        val ebConfigFile = outputDir.resolve("electron-builder-nucleus.yml")
        val ebConfig =
            ElectronBuilderConfigGenerator.generate(
                ElectronBuilderConfigContext(
                    dist = dist,
                    baseDir = request.baseDir,
                    targetFormat = targetFormat,
                    targetArch = currentArch,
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
        CoreElectronBuilderPackaging.writePackageJson(
            outputDir = outputDir,
            metadata =
                CoreElectronBuilderPackaging.PackageJsonMetadata(
                    rawName = executableName,
                    version = dist.packageVersion ?: "1.0.0",
                    description = dist.description,
                    vendor = dist.vendor,
                    homepage = dist.homepage,
                    githubOwner = dist.publish.github.takeIf { it.enabled }?.owner,
                    githubRepo = dist.publish.github.takeIf { it.enabled }?.repo,
                ),
        )
        return Triple(ebConfigFile, afterInstall, afterRemove)
    }
}

private fun resolveUpdateChannel(dist: DistributionsConfig): ReleaseChannel =
    when {
        dist.publish.github.enabled -> dist.publish.github.channel
        dist.publish.s3.enabled -> dist.publish.s3.channel
        dist.publish.generic.enabled -> dist.publish.generic.channel
        else -> ReleaseChannel.Latest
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

private fun cleanupTemporaries(
    outputDir: File,
    ebConfigFile: File,
    afterInstall: File?,
    afterRemove: File?,
) {
    for (name in listOf(".app-image", ".npm-cache", ".nucleus-icons", "build")) {
        deleteRecursivelySafe(outputDir.resolve(name))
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
