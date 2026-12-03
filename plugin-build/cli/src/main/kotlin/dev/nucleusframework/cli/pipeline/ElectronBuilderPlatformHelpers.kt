package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.packaging.DistributionsConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.CoreBridge
import dev.nucleusframework.cli.core.EmbeddedResources
import dev.nucleusframework.cli.core.ProcessRunner
import dev.nucleusframework.desktop.application.dsl.CompressionLevel
import dev.nucleusframework.desktop.application.dsl.DebSignMethod
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.AppXLogo
import dev.nucleusframework.desktop.application.internal.FlathubChecks
import dev.nucleusframework.desktop.application.internal.FlathubRepository
import dev.nucleusframework.desktop.application.internal.LinuxPolkitActions
import dev.nucleusframework.desktop.application.internal.LinuxSigner
import dev.nucleusframework.desktop.application.internal.electronbuilder.CoreElectronBuilderPackaging
import dev.nucleusframework.desktop.application.internal.files.cleanDir
import dev.nucleusframework.desktop.application.internal.files.copyTree
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.desktop.application.internal.stageAppXAssets
import dev.nucleusframework.desktop.application.internal.updateExecutableTypeInAppImage
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentOS
import java.io.File
import javax.imageio.ImageIO

private val POLKIT_FORMATS = setOf(TargetFormat.Deb, TargetFormat.Rpm, TargetFormat.Pacman)

/** Platform-specific asset preparation and post-packaging helpers for [ElectronBuilderEngine]. */
internal object ElectronBuilderPlatformHelpers {
    fun stageWorkingAppDir(
        request: PackageFormatRequest,
        sourceAppDir: File,
        packageName: String,
        executableName: String,
        logger: CliLogger,
    ): File {
        val dist = request.config.application.nativeDistributions
        val workingRoot = cleanDir(request.outputDir.resolve(".app-image"))
        val workingName = CoreElectronBuilderPackaging.resolveWorkingAppDirName(sourceAppDir, dist.macOS.bundleName)
        val workingAppDir = workingRoot.resolve(workingName)
        copyTree(sourceAppDir, workingAppDir)
        workingAppDir.resolve("resources").mkdirs()
        bundlePolkitPolicies(workingAppDir, dist, request.targetFormat)
        bundleFlathubMetadata(workingAppDir, dist, request.baseDir, request.targetFormat, executableName, logger)
        CoreElectronBuilderPackaging.createLinuxExecutableAlias(workingAppDir, packageName, executableName, logger)
        updateExecutableTypeInAppImage(
            appImageDir = workingAppDir,
            targetFormat = request.targetFormat,
            logger = logger,
            appVersion = dist.packageVersion ?: "1.0.0",
        )
        return workingAppDir
    }

    fun bundlePolkitPolicies(
        appDir: File,
        dist: DistributionsConfig,
        format: TargetFormat,
    ) {
        if (currentOS != OS.Linux || format !in POLKIT_FORMATS) return
        val coreActions = dist.linux.polkitActions.map(CoreBridge::toCorePolkitAction)
        LinuxPolkitActions.writePolicies(appDir, coreActions)
    }

    fun bundleFlathubMetadata(
        appDir: File,
        dist: DistributionsConfig,
        baseDir: File,
        format: TargetFormat,
        executableName: String,
        logger: CliLogger,
    ) {
        if (currentOS != OS.Linux || format != TargetFormat.Tar) return
        val spec = FlathubEngine.resolveSpec(dist, executableName) ?: return
        val problems = FlathubChecks.problems(spec)
        if (problems.isNotEmpty()) {
            logger.warn("Flathub metadata skipped due to validation issues: ${problems.joinToString("; ")}")
            return
        }
        val iconBytes = FlathubEngine.resolveIconBytes(dist, baseDir)
        for ((relPath, bytes) in FlathubRepository.archiveFiles(spec, iconBytes)) {
            val target = appDir.resolve(relPath)
            target.parentFile?.mkdirs()
            target.writeBytes(bytes)
        }
        logger.debug("Injected Flathub share/ metadata into tar.gz payload for ${spec.appId}")
    }

    fun prepareLinuxIconSet(
        dist: DistributionsConfig,
        baseDir: File,
        outputDir: File,
        logger: CliLogger,
    ): File? {
        if (currentOS != OS.Linux) return null
        val configured = dist.linux.iconFile?.let { resolvePath(baseDir, it) }
        if (configured != null && configured.isFile) {
            return CoreElectronBuilderPackaging.prepareLinuxIconSet(
                iconFile = configured,
                outputDir = outputDir,
                logger = logger,
                dirName = ".nucleus-icons",
            )
        }
        val sourceBytes = FlathubEngine.resolveIconBytes(dist, baseDir)
        val sourceImg = ImageIO.read(sourceBytes.inputStream()) ?: return configured
        return CoreElectronBuilderPackaging.writeLinuxIconSet(sourceImg, outputDir, dirName = ".nucleus-icons")
    }

    fun resolveWindowsIcon(
        dist: DistributionsConfig,
        baseDir: File,
        outputDir: File,
    ): File? {
        if (currentOS != OS.Windows) return null
        dist.windows.iconFile?.let { path ->
            val f = resolvePath(baseDir, path)
            if (f.isFile) return f
        }
        return EmbeddedResources.extractTo(
            EmbeddedResources.DEFAULT_ICON_WINDOWS,
            outputDir.resolve(".nucleus-default-icon.ico"),
        )
    }

    fun prepareLinuxScripts(
        dist: DistributionsConfig,
        baseDir: File,
        outputDir: File,
        format: TargetFormat,
        logger: CliLogger,
    ): Pair<File?, File?> {
        if (currentOS != OS.Linux || format !in POLKIT_FORMATS) return null to null
        val coreActions = dist.linux.polkitActions.map(CoreBridge::toCorePolkitAction)
        val userAfterInstall =
            dist.linux.afterInstall?.let { resolvePath(baseDir, it) }?.takeIf { it.isFile }?.readText()
        val userAfterRemove =
            dist.linux.afterRemove?.let { resolvePath(baseDir, it) }?.takeIf { it.isFile }?.readText()

        val afterInstallFile =
            CoreElectronBuilderPackaging.prepareLinuxAfterInstallTemplate(
                outputDir = outputDir,
                targetFormat = format,
                silentUpdate = false,
                polkitActions = coreActions,
                userScript = userAfterInstall,
                logger = logger,
            )
        val afterRemoveFile =
            CoreElectronBuilderPackaging.prepareLinuxAfterRemoveTemplate(
                outputDir = outputDir,
                targetFormat = format,
                silentUpdate = false,
                polkitActions = coreActions,
                userScript = userAfterRemove,
                logger = logger,
            )
        return afterInstallFile to afterRemoveFile
    }

    fun prepareAppXAssets(
        dist: DistributionsConfig,
        baseDir: File,
        outputDir: File,
        format: TargetFormat,
        windowsIcon: File?,
        logger: CliLogger,
    ): File? {
        if (currentOS != OS.Windows || format != TargetFormat.AppX) return null
        val appxDir = outputDir.resolve("build/appx")
        val appx = dist.windows.appx
        val logoFiles =
            mapOf(
                AppXLogo.StoreLogo to appx.storeLogo?.let { resolvePath(baseDir, it) },
                AppXLogo.Square44x44Logo to appx.square44x44Logo?.let { resolvePath(baseDir, it) },
                AppXLogo.Square150x150Logo to appx.square150x150Logo?.let { resolvePath(baseDir, it) },
                AppXLogo.Wide310x150Logo to appx.wide310x150Logo?.let { resolvePath(baseDir, it) },
            )
        val linuxFallback = dist.linux.iconFile?.let { resolvePath(baseDir, it) }
        stageAppXAssets(
            assetsDir = appxDir,
            logoFiles = logoFiles,
            fallbackIcons = listOf(windowsIcon, linuxFallback),
            onWarn = logger::warn,
        )
        return if (dist.windows.widgets.enabled) {
            EmbeddedResources.extractTo(
                EmbeddedResources.APPX_WIDGETS_MANIFEST,
                outputDir.resolve("build/appx-widgets.xml"),
            )
        } else {
            null
        }
    }

    fun recompressDebWithXz(
        outputDir: File,
        compressionLevel: CompressionLevel?,
        publishFlag: String,
        logger: CliLogger,
        runner: ProcessRunner,
    ) = CoreElectronBuilderPackaging.recompressDebWithXz(
        outputDir = outputDir,
        targetFormat = TargetFormat.Deb,
        compressionLevel = compressionLevel,
        publishFlag = publishFlag,
        exec = CoreBridge.asCoreExec(runner),
        logger = logger,
    )

    fun signLinuxArtifacts(
        outputDir: File,
        dist: DistributionsConfig,
        baseDir: File,
        format: TargetFormat,
        logger: CliLogger,
        runner: ProcessRunner,
    ) {
        val signing = dist.linux.signing
        if (currentOS != OS.Linux || !signing.enabled) return
        val shouldSign =
            when (format) {
                TargetFormat.Deb -> signing.signDeb
                TargetFormat.Rpm -> signing.signRpm
                TargetFormat.AppImage -> signing.signAppImage
                else -> false
            }
        if (!shouldSign) return
        val keyId = signing.keyId?.takeIf { it.isNotBlank() }
        if (keyId == null) {
            logger.warn("Linux signing enabled but linux.signing.keyId is not set; skipping")
            return
        }
        val keyFile = signing.privateKeyFile?.let { resolvePath(baseDir, it) }?.takeIf { it.isFile }
        val artifacts = listPackagedArtifacts(outputDir)
        LinuxSigner(CoreBridge.asCoreExec(runner), logger).sign(
            packages = artifacts,
            keyId = keyId,
            keyFile = keyFile,
            passphrase = signing.passphrase?.takeIf { it.isNotBlank() },
            debMethod = DebSignMethod.Detached,
        )
    }
}
