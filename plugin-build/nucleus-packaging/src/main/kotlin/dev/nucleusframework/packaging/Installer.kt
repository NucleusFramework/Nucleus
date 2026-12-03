package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.DebSignMethod
import dev.nucleusframework.desktop.application.dsl.PolkitActionDefinition
import dev.nucleusframework.desktop.application.dsl.PublishMode
import dev.nucleusframework.desktop.application.dsl.ReleaseChannel
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.AppXLogo
import dev.nucleusframework.desktop.application.internal.FlathubChecks
import dev.nucleusframework.desktop.application.internal.FlathubRepository
import dev.nucleusframework.desktop.application.internal.LinuxPolkitActions
import dev.nucleusframework.desktop.application.internal.LinuxSigner
import dev.nucleusframework.desktop.application.internal.NucleusBundledResources
import dev.nucleusframework.desktop.application.internal.UpdateYmlPublish
import dev.nucleusframework.desktop.application.internal.electronbuilder.CoreElectronBuilderPackaging
import dev.nucleusframework.desktop.application.internal.electronbuilder.ElectronBuilderInvocation
import dev.nucleusframework.desktop.application.internal.electronbuilder.ElectronBuilderToolManager
import dev.nucleusframework.desktop.application.internal.files.cleanDir
import dev.nucleusframework.desktop.application.internal.files.copyTree
import dev.nucleusframework.desktop.application.internal.files.deleteRecursivelySafe
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.desktop.application.internal.files.sanitizeFileName
import dev.nucleusframework.desktop.application.internal.stageAppXAssets
import dev.nucleusframework.desktop.application.internal.updateExecutableTypeInAppImage
import java.io.File
import java.util.Locale
import javax.imageio.ImageIO

/**
 * Inputs for [NucleusPackaging.packageInstaller], packaging a prepared app-image into any of the
 * distributable installer/archive [TargetFormat]s via `electron-builder`.
 */
@ExperimentalNucleusPackagingApi
public data class PackageInstallerRequest(
    /** Packaged app-image root directory (output of [NucleusPackaging.createAppImage]). */
    val appImageRoot: File,
    /** Destination directory receiving the generated installer/archive artifacts. */
    val outputDir: File,
    /** Target distributable format (e.g. `Dmg`, `Pkg`, `Deb`, `Rpm`, `AppImage`, `Nsis`, `Tar`). */
    val targetFormat: TargetFormat,
    /** Path to the `node` executable used to run `electron-builder`. */
    val nodeExecutable: File,
    /** Path to the `npm` executable used to install `electron-builder` when missing. */
    val npmExecutable: File,
    /** Persistent cache directory where `electron-builder` npm packages are installed. */
    val electronBuilderCacheDir: File,
    /** Fallback package name used when `nativeDistributions.packageName` is unset. */
    val fallbackPackageName: String,
    /** Optional project root used to resolve relative icon, script, license, and key paths. */
    val projectDir: File? = null,
    /** Optional publish mode override (defaults to `config.nativeDistributions.publish.publishMode`). */
    val publishMode: PublishMode? = null,
    /** Target operating system (defaults to the current host OS). */
    val targetOs: TargetOs = TargetOs.current(),
    /** Target CPU architecture (defaults to the current host architecture). */
    val targetArch: TargetArch = TargetArch.current(),
)

/** Result of [NucleusPackaging.packageInstaller]. */
@ExperimentalNucleusPackagingApi
public data class PackageInstallerResult(
    /** The packaged target format. */
    val format: TargetFormat,
    /** Destination directory containing the packaged artifacts. */
    val outputDir: File,
    /** Produced installer/archive artifact files (excluding internal metadata and `.yml`/`.blockmap`). */
    val artifacts: List<File>,
)

private val POLKIT_FORMATS = setOf(TargetFormat.Deb, TargetFormat.Rpm, TargetFormat.Pacman)

@OptIn(ExperimentalNucleusPackagingApi::class)
internal object InstallerStep {
    fun packageInstaller(
        config: PackagingConfig,
        request: PackageInstallerRequest,
        services: PackagingServices,
    ): PackageInstallerResult {
        val targetFormat = request.targetFormat
        check(targetFormat.targetOS == request.targetOs.toInternalOs()) {
            "Target format '${targetFormat.id}' is for ${targetFormat.targetOS} " +
                "and cannot be built on ${request.targetOs}"
        }
        val dist = config.nativeDistributions
        val outputDir = request.outputDir
        val packageName = resolvePackageName(dist, request)
        val executableName = resolveExecutableName(dist, packageName, request.targetOs)
        val sourceAppDir =
            CoreElectronBuilderPackaging.resolveAppImageDir(
                appImageRoot = request.appImageRoot,
                packageName = packageName,
                macBundleName = dist.macOS.bundleName,
            ) ?: error(
                "Could not locate app directory inside ${request.appImageRoot.absolutePath} " +
                    "(expected '$packageName')",
            )

        outputDir.mkdirs()
        UpdateYmlPublish.deleteManifests(outputDir)

        val workingAppDir =
            InstallerPlatformHelpers.stageWorkingAppDir(
                dist = dist,
                request = request,
                sourceAppDir = sourceAppDir,
                packageName = packageName,
                executableName = executableName,
                logger = services.logger,
            )

        val (ebConfigFile, afterInstall, afterRemove) =
            stageConfigAndPackageJson(dist, request, packageName, executableName, services.logger)

        val publishFlag = (request.publishMode ?: dist.publish.publishMode).id
        services.logger.lifecycle("Packaging ${targetFormat.id} via electron-builder into ${outputDir.absolutePath}")
        ElectronBuilderToolManager(services.processExecutor, services.logger).invoke(
            ElectronBuilderInvocation(
                configFile = ebConfigFile,
                prepackagedDir = workingAppDir,
                outputDir = outputDir,
                targets =
                    CoreElectronBuilderPackaging.buildElectronBuilderTargets(
                        targetFormat = targetFormat,
                        includeArchFlag = true,
                    ),
                node = request.nodeExecutable,
                npm = request.npmExecutable,
                toolDir = request.electronBuilderCacheDir,
                environment = buildEnvironment(request.nodeExecutable, outputDir),
                publishFlag = publishFlag,
            ),
        )

        if (targetFormat == TargetFormat.Deb) {
            CoreElectronBuilderPackaging.recompressDebWithXz(
                outputDir = outputDir,
                targetFormat = TargetFormat.Deb,
                compressionLevel = dist.compressionLevel,
                publishFlag = publishFlag,
                exec = services.processExecutor,
                logger = services.logger,
            )
        }
        InstallerPlatformHelpers.signLinuxArtifacts(outputDir, dist, request, services)

        cleanupTemporaries(outputDir, ebConfigFile, afterInstall, afterRemove)
        CoreElectronBuilderPackaging.generateMissingUpdateYml(
            outputDir = outputDir,
            targetFormat = targetFormat,
            channel = resolveUpdateChannel(dist),
            version = dist.packageVersion ?: "1.0.0",
            logger = services.logger,
        )

        val artifacts = listPackagedArtifacts(outputDir)
        services.logger.lifecycle("Packaged ${targetFormat.id}: ${artifacts.joinToString { it.name }}")
        return PackageInstallerResult(targetFormat, outputDir, artifacts)
    }

    private fun stageConfigAndPackageJson(
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        packageName: String,
        executableName: String,
        logger: NucleusLogger,
    ): Triple<File, File?, File?> {
        val outputDir = request.outputDir
        val targetFormat = request.targetFormat
        val linuxIconDir = InstallerPlatformHelpers.prepareLinuxIconSet(dist, request, logger)
        val windowsIcon = InstallerPlatformHelpers.resolveWindowsIcon(dist, request)
        val (afterInstall, afterRemove) = InstallerPlatformHelpers.prepareLinuxScripts(dist, request, logger)
        val appxManifest = InstallerPlatformHelpers.prepareAppXAssets(dist, request, windowsIcon, logger)
        val ebConfigFile = outputDir.resolve("electron-builder-nucleus.yml")
        val ebConfig =
            ElectronBuilderConfigBuilder.generate(
                ElectronBuilderConfigContext(
                    dist = dist,
                    projectDir = request.projectDir,
                    targetFormat = targetFormat,
                    targetArch = request.targetArch,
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

@OptIn(ExperimentalNucleusPackagingApi::class)
private object InstallerPlatformHelpers {
    fun stageWorkingAppDir(
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        sourceAppDir: File,
        packageName: String,
        executableName: String,
        logger: NucleusLogger,
    ): File {
        val workingRoot = cleanDir(request.outputDir.resolve(".app-image"))
        val workingName = CoreElectronBuilderPackaging.resolveWorkingAppDirName(sourceAppDir, dist.macOS.bundleName)
        val workingAppDir = workingRoot.resolve(workingName)
        copyTree(sourceAppDir, workingAppDir)
        workingAppDir.resolve("resources").mkdirs()
        bundlePolkitPolicies(workingAppDir, dist, request.targetFormat, request.targetOs)
        bundleFlathubMetadata(workingAppDir, dist, request, executableName, logger)
        CoreElectronBuilderPackaging.createLinuxExecutableAlias(workingAppDir, packageName, executableName, logger)
        updateExecutableTypeInAppImage(
            appImageDir = workingAppDir,
            targetFormat = request.targetFormat,
            logger = logger,
            appVersion = dist.packageVersion ?: "1.0.0",
        )
        return workingAppDir
    }

    fun prepareLinuxIconSet(
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        logger: NucleusLogger,
    ): File? {
        if (request.targetOs != TargetOs.Linux) return null
        val configured = dist.linux.iconFile?.let { resolveProjectRel(request.projectDir, it) }
        if (configured != null && configured.isFile) {
            return CoreElectronBuilderPackaging.prepareLinuxIconSet(
                iconFile = configured,
                outputDir = request.outputDir,
                logger = logger,
                dirName = ".nucleus-icons",
            )
        }
        val sourceBytes = FlathubSpecResolver.resolveLinuxIconBytes(dist, request.projectDir)
        val sourceImg = ImageIO.read(sourceBytes.inputStream()) ?: return configured
        return CoreElectronBuilderPackaging.writeLinuxIconSet(sourceImg, request.outputDir, dirName = ".nucleus-icons")
    }

    fun resolveWindowsIcon(
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
    ): File? {
        if (request.targetOs != TargetOs.Windows) return null
        dist.windows.iconFile?.let { path ->
            val f = resolveProjectRel(request.projectDir, path)
            if (f.isFile) return f
        }
        return NucleusBundledResources.extractTo(
            NucleusBundledResources.DEFAULT_ICON_WINDOWS,
            request.outputDir.resolve(".nucleus-default-icon.ico"),
        )
    }

    fun prepareLinuxScripts(
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        logger: NucleusLogger,
    ): Pair<File?, File?> {
        if (request.targetOs != TargetOs.Linux || request.targetFormat !in POLKIT_FORMATS) return null to null
        val coreActions = dist.linux.polkitActions.map(::toPolkitActionDefinition)
        val userAfterInstall =
            dist.linux.afterInstall?.let { resolveProjectRel(request.projectDir, it) }
                ?.takeIf { it.isFile }?.readText()
        val userAfterRemove =
            dist.linux.afterRemove?.let { resolveProjectRel(request.projectDir, it) }
                ?.takeIf { it.isFile }?.readText()

        val afterInstallFile =
            CoreElectronBuilderPackaging.prepareLinuxAfterInstallTemplate(
                outputDir = request.outputDir,
                targetFormat = request.targetFormat,
                silentUpdate = false,
                polkitActions = coreActions,
                userScript = userAfterInstall,
                logger = logger,
            )
        val afterRemoveFile =
            CoreElectronBuilderPackaging.prepareLinuxAfterRemoveTemplate(
                outputDir = request.outputDir,
                targetFormat = request.targetFormat,
                silentUpdate = false,
                polkitActions = coreActions,
                userScript = userAfterRemove,
                logger = logger,
            )
        return afterInstallFile to afterRemoveFile
    }

    fun prepareAppXAssets(
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        windowsIcon: File?,
        logger: NucleusLogger,
    ): File? {
        if (request.targetOs != TargetOs.Windows || request.targetFormat != TargetFormat.AppX) return null
        val appxDir = request.outputDir.resolve("build/appx")
        val appx = dist.windows.appx
        val logoFiles =
            mapOf(
                AppXLogo.StoreLogo to appx.storeLogo?.let { resolveProjectRel(request.projectDir, it) },
                AppXLogo.Square44x44Logo to appx.square44x44Logo?.let { resolveProjectRel(request.projectDir, it) },
                AppXLogo.Square150x150Logo to appx.square150x150Logo?.let { resolveProjectRel(request.projectDir, it) },
                AppXLogo.Wide310x150Logo to appx.wide310x150Logo?.let { resolveProjectRel(request.projectDir, it) },
            )
        val linuxFallback = dist.linux.iconFile?.let { resolveProjectRel(request.projectDir, it) }
        stageAppXAssets(
            assetsDir = appxDir,
            logoFiles = logoFiles,
            fallbackIcons = listOf(windowsIcon, linuxFallback),
            onWarn = logger::warn,
        )
        return if (dist.windows.widgets.enabled) {
            NucleusBundledResources.extractTo(
                NucleusBundledResources.APPX_WIDGETS_MANIFEST,
                request.outputDir.resolve("build/appx-widgets.xml"),
            )
        } else {
            null
        }
    }

    fun signLinuxArtifacts(
        outputDir: File,
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        services: PackagingServices,
    ) {
        val signing = dist.linux.signing
        if (request.targetOs != TargetOs.Linux || !signing.enabled) return
        val shouldSign =
            when (request.targetFormat) {
                TargetFormat.Deb -> signing.signDeb
                TargetFormat.Rpm -> signing.signRpm
                TargetFormat.AppImage -> signing.signAppImage
                else -> false
            }
        if (!shouldSign) return
        val keyId = signing.keyId?.takeIf { it.isNotBlank() }
        if (keyId == null) {
            services.logger.warn("Linux signing enabled but linux.signing.keyId is not set; skipping")
            return
        }
        val keyFile = signing.privateKeyFile?.let { resolveProjectRel(request.projectDir, it) }?.takeIf { it.isFile }
        val artifacts = listPackagedArtifacts(outputDir)
        LinuxSigner(services.processExecutor, services.logger).sign(
            packages = artifacts,
            keyId = keyId,
            keyFile = keyFile,
            passphrase = signing.passphrase?.takeIf { it.isNotBlank() },
            debMethod = DebSignMethod.Detached,
        )
    }

    private fun bundlePolkitPolicies(
        appDir: File,
        dist: DistributionsConfig,
        format: TargetFormat,
        targetOs: TargetOs,
    ) {
        if (targetOs != TargetOs.Linux || format !in POLKIT_FORMATS) return
        val coreActions = dist.linux.polkitActions.map(::toPolkitActionDefinition)
        LinuxPolkitActions.writePolicies(appDir, coreActions)
    }

    private fun bundleFlathubMetadata(
        appDir: File,
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        executableName: String,
        logger: NucleusLogger,
    ) {
        if (request.targetOs != TargetOs.Linux || request.targetFormat != TargetFormat.Tar) return
        val spec = FlathubSpecResolver.resolveSpec(dist, executableName) ?: return
        val problems = FlathubChecks.problems(spec)
        if (problems.isNotEmpty()) {
            logger.warn("Flathub metadata skipped due to validation issues: ${problems.joinToString("; ")}")
            return
        }
        val iconBytes = FlathubSpecResolver.resolveLinuxIconBytes(dist, request.projectDir)
        for ((relPath, bytes) in FlathubRepository.archiveFiles(spec, iconBytes)) {
            val target = appDir.resolve(relPath)
            target.parentFile?.mkdirs()
            target.writeBytes(bytes)
        }
        logger.debug("Injected Flathub share/ metadata into tar.gz payload for ${spec.appId}")
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun resolvePackageName(
    dist: DistributionsConfig,
    request: PackageInstallerRequest,
): String =
    when (request.targetOs) {
        TargetOs.Linux -> dist.linux.packageName
        TargetOs.MacOS -> dist.macOS.packageName
        TargetOs.Windows -> dist.windows.packageName
    }?.takeIf { it.isNotBlank() }
        ?: dist.packageName?.takeIf { it.isNotBlank() }
        ?: dist.appName?.let(::sanitizeFileName)
        ?: request.fallbackPackageName

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun resolveExecutableName(
    dist: DistributionsConfig,
    packageName: String,
    targetOs: TargetOs,
): String =
    if (targetOs == TargetOs.Linux) {
        sanitizeFileName(dist.linux.packageName ?: packageName).lowercase(Locale.ROOT)
    } else {
        packageName
    }

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun toPolkitActionDefinition(action: PolkitActionConfig): PolkitActionDefinition =
    PolkitActionDefinition(action.id).apply {
        message = action.message
        description = action.description
        allowActive = action.allowActive
        allowInactive = action.allowInactive
        allowAny = action.allowAny
    }

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun resolveUpdateChannel(dist: DistributionsConfig): ReleaseChannel =
    when {
        dist.publish.github.enabled -> dist.publish.github.channel
        dist.publish.s3.enabled -> dist.publish.s3.channel
        dist.publish.generic.enabled -> dist.publish.generic.channel
        else -> ReleaseChannel.Latest
    }

private fun buildEnvironment(
    nodeExecutable: File,
    outputDir: File,
): Map<String, String> =
    buildMap {
        val pathEnv = "${nodeExecutable.parentFile.absolutePath}${File.pathSeparator}${System.getenv("PATH").orEmpty()}"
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

private fun listPackagedArtifacts(outputDir: File): List<File> =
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

private fun resolveProjectRel(
    projectDir: File?,
    path: String,
): File = if (projectDir != null) resolvePath(projectDir, path) else File(path)
