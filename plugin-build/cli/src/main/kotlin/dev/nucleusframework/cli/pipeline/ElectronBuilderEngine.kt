package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.DistributionsConfig
import dev.nucleusframework.cli.config.NucleusConfig
import dev.nucleusframework.cli.config.PolkitActionConfig
import dev.nucleusframework.cli.config.PublishMode
import dev.nucleusframework.cli.config.ReleaseChannel
import dev.nucleusframework.cli.config.TargetFormat
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.FileUtils
import dev.nucleusframework.cli.core.HostArch
import dev.nucleusframework.cli.core.HostOs
import dev.nucleusframework.cli.core.LogMode
import dev.nucleusframework.cli.core.OsUtils
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.cli.core.ProcessSpec
import dev.nucleusframework.cli.core.cliFail
import dev.nucleusframework.cli.toolchains.NodeProvisioner
import dev.nucleusframework.cli.toolchains.NodeToolchain
import java.io.File
import java.util.Locale

private const val EXECUTABLE_TYPE_PROP = "nucleus.executable.type"
private const val EXECUTABLE_TYPE_MARKER_FILE = ".nucleus-executable-type"
private const val PREPACKAGED_ELECTRON_VERSION = "33.0.0"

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
 * Linux icon sets, Windows AppX assets, runs pinned `electron-builder --prepackaged`, performs
 * post-processing (DEB XZ recompression, Linux GPG signing, macOS PKG/DMG signing), cleans build
 * temporaries, and generates `latest-*.yml` auto-update manifests.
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
        val packageName = resolvePackageName(dist)
        val executableName = resolveExecutableName(dist, packageName)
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
        val ebCli = NodeProvisioner.ensureElectronBuilderCli(node, logger, runner)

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

        val args =
            buildElectronBuilderArgs(
                ebCli = ebCli,
                targetFormat = targetFormat,
                ebConfigFile = ebConfigFile,
                workingAppDir = workingAppDir,
                publishFlag = (request.publishOverride ?: dist.publish.publishMode).id,
                outputDir = outputDir,
            )

        logger.lifecycle("Packaging ${targetFormat.id} via electron-builder into ${outputDir.absolutePath}")
        runner.run(
            ProcessSpec(
                executable = node.node,
                args = args,
                workingDir = outputDir,
                environment = buildEnvironment(node, outputDir),
                logMode = LogMode.OnlyWhenVerbose,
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

    /** Injects `-Dnucleus.executable.type=<type>` into jpackage `.cfg` files and `.nucleus-executable-type`. */
    internal fun injectExecutableType(
        appDir: File,
        format: TargetFormat,
        logger: CliLogger,
    ) {
        val typeValue = format.executableTypeValue
        val cfgFiles = appDir.walkTopDown().filter { it.isFile && it.extension == "cfg" }.toList()
        for (cfg in cfgFiles) {
            val lines = cfg.readLines().toMutableList()
            val entry = "java-options=-D$EXECUTABLE_TYPE_PROP=$typeValue"
            val idx = lines.indexOfFirst { it.startsWith("java-options=-D$EXECUTABLE_TYPE_PROP=") }
            if (idx >= 0) {
                lines[idx] = entry
            } else {
                val javaOptIdx = lines.indexOfFirst { it.trim() == "[JavaOptions]" }
                if (javaOptIdx >= 0) {
                    lines.add(javaOptIdx + 1, entry)
                } else {
                    lines += "[JavaOptions]"
                    lines += entry
                }
            }
            cfg.writeText(lines.joinToString("\n") + "\n")
        }
        appDir.resolve(EXECUTABLE_TYPE_MARKER_FILE).writeText("$typeValue\n")
        logger.debug("Set $EXECUTABLE_TYPE_PROP=$typeValue (${cfgFiles.size} .cfg file(s))")
    }

    /** Renders a Polkit `.policy` XML document with CDATA-wrapped text (expat-safe). */
    internal fun renderPolkitXml(action: PolkitActionConfig): String =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE policyconfig PUBLIC "-//freedesktop//DTD PolicyKit Policy Configuration 1.0//EN"
         "http://www.freedesktop.org/standards/PolicyKit/1/policyconfig.dtd">
        <policyconfig>
          <action id="${action.id}">
            <description><![CDATA[${action.description ?: action.message}]]></description>
            <message><![CDATA[${action.message}]]></message>
            <defaults>
              <allow_any>${action.allowAny.value}</allow_any>
              <allow_inactive>${action.allowInactive.value}</allow_inactive>
              <allow_active>${action.allowActive.value}</allow_active>
            </defaults>
          </action>
        </policyconfig>
        """.trimIndent() + "\n"
}

private fun buildElectronBuilderArgs(
    ebCli: File,
    targetFormat: TargetFormat,
    ebConfigFile: File,
    workingAppDir: File,
    publishFlag: String,
    outputDir: File,
): List<String> {
    val platformFlag =
        when (OsUtils.currentOs) {
            HostOs.Linux -> "--linux"
            HostOs.MacOS -> "--mac"
            HostOs.Windows -> "--win"
        }
    return buildList {
        add(ebCli.absolutePath)
        add(platformFlag)
        add(targetFormat.electronBuilderTarget)
        add("--config")
        add(ebConfigFile.absolutePath)
        add("--config.electronVersion=$PREPACKAGED_ELECTRON_VERSION")
        add("--prepackaged")
        add(workingAppDir.absolutePath)
        add("--publish")
        add(publishFlag)
        if (OsUtils.currentArch == HostArch.Arm64) add("--arm64") else add("--x64")
        add("--project")
        add(outputDir.absolutePath)
    }
}

private fun resolvePackageName(dist: DistributionsConfig): String =
    when (OsUtils.currentOs) {
        HostOs.Linux -> dist.linux.packageName
        HostOs.MacOS -> dist.macOS.packageName
        HostOs.Windows -> null
    }?.takeIf { it.isNotBlank() }
        ?: dist.packageName?.takeIf { it.isNotBlank() }
        ?: dist.appName?.let(FileUtils::sanitizeFileName)
        ?: "app"

private fun resolveExecutableName(
    dist: DistributionsConfig,
    packageName: String,
): String =
    if (OsUtils.currentOs == HostOs.Linux) {
        FileUtils.sanitizeFileName(dist.linux.packageName ?: packageName).lowercase(Locale.ROOT)
    } else {
        packageName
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
