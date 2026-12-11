package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.dsl.CompressionLevel
import dev.nucleusframework.desktop.application.dsl.PolkitActionDefinition
import dev.nucleusframework.desktop.application.dsl.PublishMode
import dev.nucleusframework.desktop.application.dsl.ReleaseChannel
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.AppLinkHostValidator
import dev.nucleusframework.desktop.application.internal.AppXAppLinks
import dev.nucleusframework.desktop.application.internal.AppXLogo
import dev.nucleusframework.desktop.application.internal.CoreJson
import dev.nucleusframework.desktop.application.internal.FlathubChecks
import dev.nucleusframework.desktop.application.internal.FlathubRepository
import dev.nucleusframework.desktop.application.internal.LinuxPolkitActions
import dev.nucleusframework.desktop.application.internal.LinuxSigner
import dev.nucleusframework.desktop.application.internal.LinuxUpdateHelper
import dev.nucleusframework.desktop.application.internal.MACOS_DMG_TITLE_BAR_HEIGHT
import dev.nucleusframework.desktop.application.internal.MacAppLinks
import dev.nucleusframework.desktop.application.internal.MacDmgLzma
import dev.nucleusframework.desktop.application.internal.MacPkgScripts
import dev.nucleusframework.desktop.application.internal.MacSigner
import dev.nucleusframework.desktop.application.internal.MacSignerImpl
import dev.nucleusframework.desktop.application.internal.NoCertificateSigner
import dev.nucleusframework.desktop.application.internal.NsisIncludeBuilder
import dev.nucleusframework.desktop.application.internal.NucleusBundledResources
import dev.nucleusframework.desktop.application.internal.UpdateYmlChecksums
import dev.nucleusframework.desktop.application.internal.UpdateYmlPublish
import dev.nucleusframework.desktop.application.internal.WindowsAppImageSigner
import dev.nucleusframework.desktop.application.internal.WindowsHotUpdateLayout
import dev.nucleusframework.desktop.application.internal.WindowsKitsLocator
import dev.nucleusframework.desktop.application.internal.WindowsWidgetsPackaging
import dev.nucleusframework.desktop.application.internal.electronbuilder.CoreElectronBuilderPackaging
import dev.nucleusframework.desktop.application.internal.electronbuilder.ElectronBuilderInvocation
import dev.nucleusframework.desktop.application.internal.electronbuilder.ElectronBuilderToolManager
import dev.nucleusframework.desktop.application.internal.files.copyTree
import dev.nucleusframework.desktop.application.internal.files.deleteRecursivelySafe
import dev.nucleusframework.desktop.application.internal.files.isDylibPath
import dev.nucleusframework.desktop.application.internal.files.resolvePath
import dev.nucleusframework.desktop.application.internal.files.sanitizeFileName
import dev.nucleusframework.desktop.application.internal.padDmgBackgroundForTitleBar
import dev.nucleusframework.desktop.application.internal.readImageDimensions
import dev.nucleusframework.desktop.application.internal.stageAppXAssets
import dev.nucleusframework.desktop.application.internal.updateExecutableTypeInAppImage
import dev.nucleusframework.desktop.application.internal.validation.ValidatedMacOSSigningSettings
import dev.nucleusframework.desktop.application.internal.validation.validateMacOSSigningSettings
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.findExecutableInPath
import java.io.File
import java.nio.file.LinkOption
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile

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
    /**
     * Persistent cache directory where `electron-builder` npm packages are installed.
     * Defaults to [NucleusToolchains.defaultElectronBuilderCacheDir] when `null`.
     */
    val electronBuilderCacheDir: File? = null,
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
    /** Optional explicit executable name override (otherwise resolved from [PackagingConfig]). */
    val executableName: String? = null,
    /** Optional runtime `NucleusApp.appId` used for Windows NSIS `%APPDATA%` uninstall cleanup. */
    val runtimeAppId: String? = null,
    /** Optional macOS `.app` bundle directory name override (without `.app`). */
    val macBundleName: String? = null,
    /** Optional resolved package version override for [targetFormat]. */
    val packageVersion: String? = null,
    /** Optional Linux `StartupWMClass` override. */
    val startupWMClass: String? = null,
    /** Optional store-sandbox override (defaults to `DistributionsConfig.isSandboxed(targetFormat)`). */
    val sandboxed: Boolean? = null,
    /**
     * When `true`, provisions the electron-builder npm toolchain into `outputDir/.electron-builder-tool`
     * and deletes it together with build temporaries when packaging completes (for isolated Gradle builds).
     */
    val cleanToolDir: Boolean = false,
    /** Whether [appImageRoot] itself may be treated directly as the app directory when it holds `bin/`/`Contents/`. */
    val allowDirectAppImageRoot: Boolean = true,
    /** Optional override for the macOS app entitlements plist file. */
    val macEntitlementsFile: File? = null,
    /** Optional override for the macOS runtime entitlements plist file. */
    val macRuntimeEntitlementsFile: File? = null,
    /** Directories searched when resolving a relative `macOS.signing.keychain` path. */
    val keychainSearchDirs: List<File> = emptyList(),
    /** Optional explicit Flathub icon file override used when bundling metadata into Linux `Tar`. */
    val flathubIconFile: File? = null,
    /** Optional fallback executable path written into bundled Flathub metadata on Linux `Tar`. */
    val flathubFallbackExecutable: String? = null,
    /** Optional Flathub release version override. */
    val flathubReleaseVersionOverride: String? = null,
    /** Optional Flathub release date (`YYYY-MM-DD`) override. */
    val flathubReleaseDateOverride: String? = null,
    /** Optional fallback Windows `.ico` icon used when `windows.iconFile` is unset. */
    val windowsIconFallback: File? = null,
    /** Optional fallback Linux `.png` icon used when `linux.iconFile` is unset. */
    val linuxIconFallback: File? = null,
    /** Optional publish-mode override read from an environment variable (e.g. `NUCLEUS_PUBLISH_MODE`). */
    val envPublishOverride: String? = null,
)

/** Inputs for [NucleusPackaging.resolveInstallerInputs]. */
@ExperimentalNucleusPackagingApi
public data class ResolveInstallerInputsRequest(
    val targetFormat: TargetFormat,
    val fallbackPackageName: String,
    val projectDir: File? = null,
    val targetArch: TargetArch = TargetArch.current(),
    val executableName: String? = null,
    val macBundleName: String? = null,
    val startupWMClass: String? = null,
    val redactSecrets: Boolean = true,
)

/** Snapshot of installer configuration and referenced files for build-tool up-to-date tracking. */
@ExperimentalNucleusPackagingApi
public data class ResolvedInstallerInputs(
    /** Rendered `electron-builder` YAML configuration. */
    val configYaml: String,
    /** Config YAML plus settings read directly by [NucleusPackaging.packageInstaller]. */
    val settingsFingerprint: String,
    /** Input files referenced by the installer configuration for [ResolveInstallerInputsRequest.targetFormat]. */
    val referencedFiles: List<File>,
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
private val NSIS_FORMATS = setOf(TargetFormat.Nsis, TargetFormat.NsisWeb, TargetFormat.Exe)
private val LINUX_SIGNED_FORMATS = setOf(TargetFormat.Deb, TargetFormat.Rpm)

@OptIn(ExperimentalNucleusPackagingApi::class)
@Suppress("TooManyFunctions")
internal object InstallerStep {
    fun resolveInputs(
        config: PackagingConfig,
        request: ResolveInstallerInputsRequest,
    ): ResolvedInstallerInputs {
        val dist = config.nativeDistributions
        val targetFormat = request.targetFormat
        val targetOs = targetFormat.targetOS.toTargetOs()
        val packageName = resolvePackageName(dist, targetOs, request.fallbackPackageName)
        val rawExecutable = request.executableName ?: defaultExecutableName(dist, packageName, targetOs)
        val executableName =
            CoreElectronBuilderPackaging.resolveLinuxExecutableName(
                targetFormat = targetFormat,
                snapName = dist.linux.snap.name,
                executableName = rawExecutable,
            ) ?: rawExecutable
        val macBundleName = request.macBundleName ?: dist.macOS.bundleName

        val builder = ElectronBuilderConfigBuilder(redactSecrets = request.redactSecrets)
        val ctx =
            ElectronBuilderConfigContext(
                dist = dist,
                projectDir = request.projectDir,
                targetFormat = targetFormat,
                targetArch = request.targetArch,
                executableName = executableName,
                macBundleName = macBundleName,
                startupWMClass = request.startupWMClass,
                redactSecrets = request.redactSecrets,
            )
        val configYaml = builder.generate(ctx)
        val files = builder.referencedFiles.toMutableSet()
        if (targetFormat == TargetFormat.AppX) {
            files += WindowsWidgetsPackaging.files(dist.windows.widgets, request.projectDir)
        }
        if (targetOs == TargetOs.Linux && targetFormat in LINUX_SIGNED_FORMATS) {
            dist.linux.signing.privateKeyFile
                ?.takeIf { it.isNotBlank() }
                ?.let { files += resolveProjectRel(request.projectDir, it) }
        }
        val settingsFingerprint =
            buildString {
                append(configYaml)
                appendLine("# read by the task action")
                appendLine("publishMode: ${dist.publish.publishMode.id}")
                appendLine("description: ${dist.description}")
                appendLine("vendor: ${dist.vendor}")
                when (targetOs) {
                    TargetOs.Linux -> {
                        if (targetFormat in LINUX_SIGNED_FORMATS) {
                            val signing = dist.linux.signing
                            appendLine("linuxSigning.enabled: ${signing.enabled}")
                            appendLine("linuxSigning.keyId: ${signing.keyId}")
                            appendLine("linuxSigning.passphrase: ${!signing.passphrase.isNullOrEmpty()}")
                            appendLine("linuxSigning.debMethod: ${signing.debMethod}")
                            appendLine("linuxSigning.silentUpdate: ${signing.silentUpdate}")
                        }
                        if (targetFormat in POLKIT_FORMATS) {
                            for (action in dist.linux.polkitActions) {
                                val xml = LinuxPolkitActions.policyXml(toPolkitActionDefinition(action))
                                appendLine("polkitAction: $xml")
                            }
                        }
                    }
                    TargetOs.Windows -> {
                        appendLine("windowsSigning.signNativeLibraries: ${dist.windows.signing.signNativeLibraries}")
                        appendLine("appName: ${dist.appName}")
                        if (targetFormat == TargetFormat.AppX) {
                            appendLine(WindowsWidgetsPackaging.describe(dist.windows.widgets))
                            appendLine("appLinks: ${dist.appLinks}")
                        }
                    }
                    TargetOs.MacOS -> {
                        appendLine("installationPath: ${dist.macOS.installationPath}")
                        appendLine("appLinks: ${dist.appLinks}")
                        if (targetFormat != TargetFormat.Dmg) {
                            builder.renderMacDmgSection(this, ctx)
                        }
                    }
                }
            }
        return ResolvedInstallerInputs(
            configYaml = configYaml,
            settingsFingerprint = settingsFingerprint,
            referencedFiles = files.toList(),
        )
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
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
        val outputDir = request.outputDir
        if (shouldSkipForMissingTool(request, services.logger)) {
            return PackageInstallerResult(targetFormat, outputDir, emptyList())
        }

        val dist = config.nativeDistributions
        val packageName = resolvePackageName(dist, request.targetOs, request.fallbackPackageName)
        val rawExecutable = request.executableName ?: defaultExecutableName(dist, packageName, request.targetOs)
        val executableName =
            CoreElectronBuilderPackaging.resolveLinuxExecutableName(
                targetFormat = targetFormat,
                snapName = dist.linux.snap.name,
                executableName = rawExecutable,
            ) ?: rawExecutable
        val macBundleName = request.macBundleName ?: dist.macOS.bundleName
        val sandboxed = request.sandboxed ?: dist.isSandboxed(targetFormat)
        val effectiveVersion =
            request.packageVersion?.takeIf { it.isNotBlank() }
                ?: resolveFormatVersion(dist, targetFormat)
                ?: dist.packageVersion?.takeIf { it.isNotBlank() }

        val sourceAppDir =
            CoreElectronBuilderPackaging.resolveAppImageDir(
                appImageRoot = request.appImageRoot,
                packageName = packageName,
                macBundleName = macBundleName,
                allowDirectRoot = request.allowDirectAppImageRoot,
            ) ?: error(
                "Could not locate app directory inside ${request.appImageRoot.absolutePath} " +
                    "(expected '$packageName' or '${macBundleName ?: packageName}.app')",
            )

        outputDir.mkdirs()
        UpdateYmlPublish.deleteManifests(outputDir)

        val workingAppDir =
            InstallerPlatformHelpers.stageWorkingAppDir(
                request = request,
                sourceAppDir = sourceAppDir,
                macBundleName = macBundleName,
                services = services,
            )

        val macSigner = InstallerMacSigningHelper.createMacSigner(dist, request, sandboxed, services)
        val silentUpdate = isLinuxSilentUpdateEnabled(dist, targetFormat, request.targetOs, services.logger)
        InstallerPlatformHelpers.bundleSilentUpdateArtifacts(workingAppDir, dist, request, silentUpdate, services)
        InstallerPlatformHelpers.bundlePolkitPolicies(workingAppDir, dist, targetFormat, request.targetOs)
        InstallerPlatformHelpers.bundleFlathubMetadata(
            workingAppDir,
            dist,
            request,
            executableName,
            effectiveVersion,
            services.logger,
        )
        CoreElectronBuilderPackaging.createLinuxExecutableAlias(
            workingAppDir,
            packageName,
            executableName,
            services.logger,
        )
        updateExecutableTypeInAppImage(
            appImageDir = workingAppDir,
            targetFormat = targetFormat,
            logger = services.logger,
            appVersion = effectiveVersion,
        )

        val hotUpdateLayout =
            InstallerPlatformHelpers.applyWindowsHotUpdateLayout(
                workingAppDir = workingAppDir,
                request = request,
                effectiveVersion = effectiveVersion,
                logger = services.logger,
            )
        InstallerPlatformHelpers.signWindowsAppImage(dist, request, workingAppDir, packageName, services)
        InstallerMacSigningHelper.ensureMacSigning(
            workingAppDir = workingAppDir,
            dist = dist,
            request = request,
            sandboxed = sandboxed,
            macSigner = macSigner,
            executableName = executableName,
            services = services,
        )

        val (appxTemplate, appxExtensions) =
            InstallerPlatformHelpers.stageAppXManifest(
                dist = dist,
                appDir = workingAppDir,
                outputDir = outputDir,
                executableName = executableName,
                request = request,
                logger = services.logger,
            )

        val linuxIconDir = InstallerPlatformHelpers.prepareLinuxIconSet(dist, request, services.logger)
        val windowsIcon = InstallerPlatformHelpers.resolveWindowsIcon(dist, request, services.logger)
        val (afterInstall, afterRemove) =
            InstallerPlatformHelpers.prepareLinuxScripts(dist, request, silentUpdate, services.logger)
        if (request.targetOs == TargetOs.Windows && targetFormat == TargetFormat.AppX) {
            InstallerPlatformHelpers.stageAppXAssets(dist, request, windowsIcon, services.logger)
        }
        if (request.targetOs == TargetOs.MacOS && targetFormat == TargetFormat.Pkg) {
            InstallerPlatformHelpers.stagePkgScripts(dist, request, sandboxed, services.logger)
        }

        val (dmgBackgroundOverride, dmgWindowWidth, dmgWindowHeight) =
            InstallerDmgHelper.prepareDmgBackground(dist, request, services.logger)
        val nsisInclude =
            if (request.targetOs == TargetOs.Windows && targetFormat in NSIS_FORMATS) {
                NsisIncludeBuilder.generateNsisInclude(
                    dist = dist,
                    projectDir = request.projectDir,
                    appDir = workingAppDir,
                    outputDir = outputDir,
                    hotUpdateLayout = hotUpdateLayout,
                    runtimeAppId = request.runtimeAppId,
                    logger = services.logger,
                )
            } else {
                null
            }

        val ebConfigFile = outputDir.resolve("electron-builder.yml")
        val ebConfig =
            ElectronBuilderConfigBuilder(redactSecrets = false).generate(
                ElectronBuilderConfigContext(
                    dist = dist,
                    projectDir = request.projectDir,
                    targetFormat = targetFormat,
                    targetArch = request.targetArch,
                    executableName = executableName,
                    macBundleName = macBundleName,
                    startupWMClass = request.startupWMClass ?: dist.linux.startupWMClass,
                    linuxIconOverride = linuxIconDir,
                    windowsIconOverride = windowsIcon,
                    linuxAfterInstall = afterInstall,
                    linuxAfterRemove = afterRemove,
                    dmgBackgroundOverride = dmgBackgroundOverride,
                    dmgWindowWidthOverride = dmgWindowWidth,
                    dmgWindowHeightOverride = dmgWindowHeight,
                    nsisInclude = nsisInclude,
                    appxManifestTemplate = appxTemplate,
                    appxManifestExtensions = appxExtensions,
                ),
            )
        ebConfigFile.writeText(ebConfig)
        CoreElectronBuilderPackaging.writePackageJson(
            outputDir = outputDir,
            metadata =
                CoreElectronBuilderPackaging.PackageJsonMetadata(
                    rawName = executableName,
                    version = effectiveVersion,
                    description = dist.description,
                    vendor = dist.vendor,
                    homepage = dist.homepage,
                    githubOwner = dist.publish.github.takeIf { it.enabled }?.owner,
                    githubRepo = dist.publish.github.takeIf { it.enabled }?.repo,
                ),
        )

        InstallerPlatformHelpers.cleanupParasiticFiles(outputDir, packageName, request.targetOs, services.logger)

        val publishFlag = resolvePublishFlag(dist, request.publishMode, request.envPublishOverride, services.logger)
        val extraConfigArgs =
            if (targetFormat == TargetFormat.Snap && dist.publish.github.enabled) {
                listOf("--config.snap.publish=github")
            } else {
                emptyList()
            }
        val toolDir =
            if (request.cleanToolDir) {
                File(outputDir, CoreElectronBuilderPackaging.ELECTRON_BUILDER_TOOL_DIR_NAME)
            } else {
                request.electronBuilderCacheDir ?: NucleusToolchains.defaultElectronBuilderCacheDir()
            }
        val ebEnvironment =
            InstallerEnvHelpers.resolveElectronBuilderEnvironment(
                targetFormat,
                request.targetOs,
                request.targetArch,
                services.logger,
            ) +
                InstallerEnvHelpers.isolatedCacheEnv(outputDir) +
                InstallerMacSigningHelper.pkgInstallerSigningEnv(
                    targetFormat,
                    request.targetOs,
                    sandboxed,
                    macSigner,
                )

        services.logger.lifecycle("Packaging ${targetFormat.id} via electron-builder into ${outputDir.absolutePath}")
        ElectronBuilderToolManager(services.processExecutor, services.logger).invoke(
            ElectronBuilderInvocation(
                configFile = ebConfigFile,
                prepackagedDir = workingAppDir,
                outputDir = outputDir,
                targets =
                    CoreElectronBuilderPackaging.buildElectronBuilderTargets(
                        targetFormat,
                        includeArchFlag = false,
                    ),
                extraConfigArgs = extraConfigArgs,
                node = request.nodeExecutable,
                npm = request.npmExecutable,
                toolDir = toolDir,
                environment = ebEnvironment,
                publishFlag = publishFlag,
            ),
        )

        if (targetFormat == TargetFormat.Pkg) {
            InstallerMacSigningHelper.signPkgInstaller(outputDir, request.targetOs, sandboxed, macSigner, services)
            InstallerMacSigningHelper.verifyDeveloperIdPkgSignature(
                outputDir,
                request.targetOs,
                sandboxed,
                macSigner,
                services,
            )
        }
        CoreElectronBuilderPackaging.recompressDebWithXz(
            outputDir = outputDir,
            targetFormat = targetFormat,
            compressionLevel = dist.compressionLevel,
            publishFlag = publishFlag,
            exec = services.processExecutor,
            logger = services.logger,
        )
        InstallerPlatformHelpers.signLinuxArtifacts(outputDir, dist, request, silentUpdate, services)
        InstallerDmgHelper.postProcessDmg(outputDir, dist, request, publishFlag, macSigner, services)

        InstallerPlatformHelpers.cleanupParasiticFiles(outputDir, packageName, request.targetOs, services.logger)
        InstallerEnvHelpers.cleanupBuildTemporaries(
            outputDir = outputDir,
            ebConfigFile = ebConfigFile,
            afterInstall = afterInstall,
            afterRemove = afterRemove,
            nsisInclude = nsisInclude,
            cleanToolDir = request.cleanToolDir,
            logger = services.logger,
        )
        InstallerMetadataHelper.exportPackagingMetadata(
            outputDir = outputDir,
            dist = dist,
            request = request,
            packageName = packageName,
            executableName = executableName,
            macBundleName = macBundleName,
            macSigner = macSigner,
            logger = services.logger,
        )
        CoreElectronBuilderPackaging.generateMissingUpdateYml(
            outputDir = outputDir,
            targetFormat = targetFormat,
            channel = resolveUpdateChannel(dist),
            version = effectiveVersion ?: "0.0.0",
            logger = services.logger,
        )

        val artifacts = listPackagedArtifacts(outputDir)
        services.logger.lifecycle("Packaged ${targetFormat.id}: ${artifacts.joinToString { it.name }}")
        return PackageInstallerResult(targetFormat, outputDir, artifacts)
    }

    private fun shouldSkipForMissingTool(
        request: PackageInstallerRequest,
        logger: NucleusLogger,
    ): Boolean {
        if (request.targetOs != TargetOs.Linux) return false
        return when (request.targetFormat) {
            TargetFormat.Snap -> {
                if (request.targetArch == TargetArch.Arm64) {
                    logger.lifecycle(
                        "Skipping Snap packaging on arm64: electron-builder uses " +
                            "build-snaps (gnome-3-28-1804) unavailable for arm64.",
                    )
                    true
                } else {
                    false
                }
            }
            TargetFormat.Flatpak -> {
                if (findExecutableInPath("flatpak") == null) {
                    logger.lifecycle(
                        "Skipping Flatpak packaging: 'flatpak' is not available on this runner. " +
                            "Install it with: sudo apt-get install -y flatpak flatpak-builder",
                    )
                    true
                } else {
                    false
                }
            }
            else -> false
        }
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
@Suppress("TooManyFunctions")
private object InstallerPlatformHelpers {
    private const val DELETE_MAX_RETRIES = 5
    private const val DELETE_RETRY_DELAY_MS = 1000L

    fun stageWorkingAppDir(
        request: PackageInstallerRequest,
        sourceAppDir: File,
        macBundleName: String?,
        services: PackagingServices,
    ): File {
        val workingRoot = request.outputDir.resolve(".app-image")
        val workingName = CoreElectronBuilderPackaging.resolveWorkingAppDirName(sourceAppDir, macBundleName)
        val workingAppDir = workingRoot.resolve(workingName)
        if (workingAppDir.exists()) {
            deleteWithRetry(workingAppDir, services.logger)
        }
        copyTree(sourceAppDir, workingAppDir)
        if (request.targetOs != TargetOs.MacOS) {
            workingAppDir.resolve("resources").mkdirs()
        }
        return workingAppDir
    }

    fun applyWindowsHotUpdateLayout(
        workingAppDir: File,
        request: PackageInstallerRequest,
        effectiveVersion: String?,
        logger: NucleusLogger,
    ): Boolean {
        if (request.targetOs != TargetOs.Windows || request.targetFormat !in NSIS_FORMATS) return false
        val version = effectiveVersion?.takeIf { it.isNotBlank() } ?: "1.0.0"
        val applied = WindowsHotUpdateLayout.apply(workingAppDir, version)
        if (applied) {
            logger.info(
                "Laid the app image out for hot updates " +
                    "(versions\\${WindowsHotUpdateLayout.versionDirName(version)})",
            )
        } else {
            logger.info("Hot update layout skipped: not a jpackage app image")
        }
        return applied
    }

    fun signWindowsAppImage(
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        workingAppDir: File,
        packageName: String,
        services: PackagingServices,
    ) {
        val signing = dist.windows.signing
        if (request.targetOs != TargetOs.Windows || !signing.enabled) return
        val resolvedCert =
            signing.certificateFile?.takeIf { it.isNotBlank() }?.let {
                resolveProjectRel(request.projectDir, it).absolutePath
            }
        WindowsAppImageSigner(
            settings = signing.copy(certificateFile = resolvedCert),
            description = dist.appName ?: dist.packageName ?: packageName,
            architecture = request.targetArch.toInternalArch(),
            workDir = request.outputDir.resolve(".nucleus-signing"),
            exec = services.processExecutor,
            logger = services.logger,
        ).sign(workingAppDir)
    }

    fun prepareLinuxIconSet(
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        logger: NucleusLogger,
    ): File? {
        if (request.targetOs != TargetOs.Linux) return null
        val configured =
            dist.linux.iconFile?.takeIf { it.isNotBlank() }?.let { resolveProjectRel(request.projectDir, it) }
                ?: request.linuxIconFallback
        if (configured != null) {
            return CoreElectronBuilderPackaging.prepareLinuxIconSet(
                iconFile = configured,
                outputDir = request.outputDir,
                logger = logger,
                dirName = ".nucleus-icons",
            )
        }
        val sourceBytes = FlathubSpecResolver.resolveLinuxIconBytes(dist, request.projectDir)
        val sourceImg = ImageIO.read(sourceBytes.inputStream()) ?: return null
        return CoreElectronBuilderPackaging.writeLinuxIconSet(sourceImg, request.outputDir, dirName = ".nucleus-icons")
    }

    fun resolveWindowsIcon(
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        logger: NucleusLogger,
    ): File? {
        if (request.targetOs != TargetOs.Windows) return null
        val configured =
            dist.windows.iconFile?.takeIf { it.isNotBlank() }?.let { resolveProjectRel(request.projectDir, it) }
                ?: request.windowsIconFallback
        if (configured != null) {
            if (configured.isFile) return configured
            logger.warn("Windows icon file not found: ${configured.absolutePath}")
            return null
        }
        return NucleusBundledResources.extractTo(
            NucleusBundledResources.DEFAULT_ICON_WINDOWS,
            request.outputDir.resolve(".nucleus-default-icon.ico"),
        )
    }

    fun prepareLinuxScripts(
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        silentUpdate: Boolean,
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
                silentUpdate = silentUpdate,
                polkitActions = coreActions,
                userScript = userAfterInstall,
                logger = logger,
            )
        val afterRemoveFile =
            CoreElectronBuilderPackaging.prepareLinuxAfterRemoveTemplate(
                outputDir = request.outputDir,
                targetFormat = request.targetFormat,
                silentUpdate = silentUpdate,
                polkitActions = coreActions,
                userScript = userAfterRemove,
                logger = logger,
            )
        return afterInstallFile to afterRemoveFile
    }

    fun stageAppXManifest(
        dist: DistributionsConfig,
        appDir: File,
        outputDir: File,
        executableName: String,
        request: PackageInstallerRequest,
        logger: NucleusLogger,
    ): Pair<File?, File?> {
        if (dist.appLinks.isNotEmpty() &&
            request.targetOs == TargetOs.Windows &&
            request.targetFormat != TargetFormat.AppX
        ) {
            logger.warn(
                "appLinks: ${request.targetFormat.name} has no package identity, so its https:// links keep opening " +
                    "in the browser. Only the AppX / MSIX package registers them.",
            )
        }
        if (request.targetOs != TargetOs.Windows || request.targetFormat != TargetFormat.AppX) return null to null
        val widgets = dist.windows.widgets
        val hosts =
            if (dist.appLinks.isEmpty()) {
                emptyList()
            } else {
                try {
                    AppLinkHostValidator.normalize(dist.appLinks)
                } catch (e: IllegalArgumentException) {
                    throw IllegalStateException(e.message ?: "Invalid appLinks host", e)
                }
            }
        if (widgets.definitions.isEmpty() && hosts.isEmpty()) return null to null

        val customExtensions =
            dist.windows.appx.customExtensions
                ?.takeIf { it.isNotBlank() }
                ?.let { resolveProjectRel(request.projectDir, it) }
                ?.takeIf { it.isFile }
                ?.readText()
                .orEmpty()
        val extraExtensions =
            (if (hosts.isEmpty()) "" else AppXAppLinks.extensionsXml(hosts)) + customExtensions
        if (widgets.definitions.isEmpty()) {
            val extensions = outputDir.resolve("appx-extensions.xml").apply { writeText(extraExtensions) }
            return null to extensions
        }
        val staged =
            WindowsWidgetsPackaging.stage(
                widgets = widgets,
                identity = WindowsWidgetsPackaging.identity(dist),
                displayName = WindowsWidgetsPackaging.displayName(dist),
                executableName = executableName,
                appImageDir = appDir,
                workDir = outputDir.resolve("widgets"),
                extraExtensions = extraExtensions,
                projectDir = request.projectDir,
                warn = logger::warn,
            )
        return staged.manifestTemplate to staged.extensions
    }

    fun stageAppXAssets(
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        windowsIcon: File?,
        logger: NucleusLogger,
    ) {
        val appxDir = request.outputDir.resolve("build/appx")
        val appx = dist.windows.appx
        val logoFiles =
            mapOf(
                AppXLogo.StoreLogo to appx.storeLogo?.let { resolveProjectRel(request.projectDir, it) },
                AppXLogo.Square44x44Logo to appx.square44x44Logo?.let { resolveProjectRel(request.projectDir, it) },
                AppXLogo.Square150x150Logo to appx.square150x150Logo?.let { resolveProjectRel(request.projectDir, it) },
                AppXLogo.Wide310x150Logo to appx.wide310x150Logo?.let { resolveProjectRel(request.projectDir, it) },
            )
        val linuxFallback =
            dist.linux.iconFile?.takeIf { it.isNotBlank() }?.let { resolveProjectRel(request.projectDir, it) }
                ?: request.linuxIconFallback
        stageAppXAssets(
            assetsDir = appxDir,
            logoFiles = logoFiles,
            fallbackIcons = listOf(windowsIcon, linuxFallback),
            onWarn = logger::warn,
        )
    }

    fun stagePkgScripts(
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        sandboxed: Boolean,
        logger: NucleusLogger,
    ) {
        val pre =
            dist.macOS.pkg.preInstallScript
                ?.takeIf { it.isNotBlank() }
                ?.let { resolveProjectRel(request.projectDir, it) }
        val post =
            dist.macOS.pkg.postInstallScript
                ?.takeIf { it.isNotBlank() }
                ?.let { resolveProjectRel(request.projectDir, it) }
        val staged =
            MacPkgScripts.stage(
                buildResourcesDir = request.outputDir.resolve("build"),
                preInstall = pre,
                postInstall = post,
                appStore = sandboxed,
            )
        if (staged != null) {
            logger.info("Staged PKG install scripts: ${staged.listFiles()?.map { it.name }}")
        }
    }

    fun signLinuxArtifacts(
        outputDir: File,
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        silentUpdate: Boolean,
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
        if (artifacts.isEmpty()) {
            services.logger.warn("Linux signing enabled but no artifacts found in ${outputDir.absolutePath}")
            return
        }
        LinuxSigner(services.processExecutor, services.logger).sign(
            packages = artifacts,
            keyId = keyId,
            keyFile = keyFile,
            passphrase = signing.passphrase?.takeIf { it.isNotBlank() },
            debMethod = signing.debMethod,
            requireDetachedSignature = silentUpdate,
        )
    }

    fun bundleSilentUpdateArtifacts(
        workingAppDir: File,
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        silentUpdate: Boolean,
        services: PackagingServices,
    ) {
        if (!silentUpdate) return
        val signing = dist.linux.signing
        val keyId = signing.keyId?.takeIf { it.isNotBlank() } ?: return
        val keyFile = signing.privateKeyFile?.let { resolveProjectRel(request.projectDir, it) }?.takeIf { it.isFile }
        val keyDest = workingAppDir.resolve(LinuxUpdateHelper.PUBLIC_KEY_RELATIVE_PATH)
        keyDest.parentFile?.mkdirs()
        LinuxSigner(services.processExecutor, services.logger).exportPublicKey(
            keyId = keyId,
            keyFile = keyFile,
            passphrase = signing.passphrase?.takeIf { it.isNotBlank() },
            destination = keyDest,
        )
        LinuxUpdateHelper.writeHelper(workingAppDir)
        services.logger.lifecycle(
            "Bundled silent-update artifacts " +
                "(${LinuxUpdateHelper.HELPER_FILE_NAME}, ${LinuxUpdateHelper.PUBLIC_KEY_RELATIVE_PATH})",
        )
    }

    fun bundlePolkitPolicies(
        appDir: File,
        dist: DistributionsConfig,
        format: TargetFormat,
        targetOs: TargetOs,
    ) {
        if (targetOs != TargetOs.Linux || format !in POLKIT_FORMATS) return
        val coreActions = dist.linux.polkitActions.map(::toPolkitActionDefinition)
        LinuxPolkitActions.writePolicies(appDir, coreActions)
    }

    @Suppress("LongParameterList")
    fun bundleFlathubMetadata(
        appDir: File,
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        executableName: String,
        effectiveVersion: String?,
        logger: NucleusLogger,
    ) {
        if (request.targetOs != TargetOs.Linux || request.targetFormat != TargetFormat.Tar) return
        val spec =
            FlathubSpecResolver.resolveSpec(
                dist = dist,
                executableName = request.flathubFallbackExecutable ?: executableName,
                releaseVersionOverride = request.flathubReleaseVersionOverride,
                releaseDateOverride = request.flathubReleaseDateOverride,
            ) ?: return
        val resolvedSpec =
            if (effectiveVersion != null && spec.archiveVersion != effectiveVersion) {
                spec.copy(
                    version = request.flathubReleaseVersionOverride ?: dist.linux.flathub.version ?: effectiveVersion,
                    archiveVersion = effectiveVersion,
                )
            } else {
                spec
            }
        val iconBytes = resolveFlathubIconBytes(dist, request)
        val problems = FlathubChecks.problems(resolvedSpec) + listOfNotNull(FlathubChecks.iconProblem(iconBytes))
        check(problems.isEmpty()) {
            "linux { flathub { } } is not ready for Flathub:\n" + problems.joinToString("\n") { "  - $it" }
        }
        for ((relPath, bytes) in FlathubRepository.archiveFiles(resolvedSpec, iconBytes)) {
            val target = appDir.resolve(relPath)
            target.parentFile?.mkdirs()
            target.writeBytes(bytes)
        }
        logger.debug("Injected Flathub share/ metadata into tar.gz payload for ${resolvedSpec.appId}")
    }

    private fun resolveFlathubIconBytes(
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
    ): ByteArray {
        request.flathubIconFile?.let { file ->
            check(file.isFile) { "Flathub icon file not found: ${file.absolutePath}" }
            return file.readBytes()
        }
        return FlathubSpecResolver.resolveFlathubIconBytes(dist, request.projectDir)
    }

    fun cleanupParasiticFiles(
        outputDir: File,
        packageName: String,
        targetOs: TargetOs,
        logger: NucleusLogger,
    ) {
        if (targetOs != TargetOs.Windows) return
        val knownParasitic = setOf("java.exe", "javaw.exe")
        val rawLauncherName = "$packageName.exe"
        outputDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            if (file.name in knownParasitic || file.name.equals(rawLauncherName, ignoreCase = true)) {
                logger.info("Removing parasitic executable from output: ${file.name}")
                file.delete()
            }
        }
    }

    private fun deleteWithRetry(
        dir: File,
        logger: NucleusLogger,
    ) {
        for (attempt in 1..DELETE_MAX_RETRIES) {
            killProcessesIn(dir, logger)
            deleteRecursivelySafe(dir)
            if (!dir.exists()) return
            logger.warn("Failed to delete ${dir.absolutePath} (attempt $attempt/$DELETE_MAX_RETRIES)")
            if (attempt < DELETE_MAX_RETRIES) Thread.sleep(DELETE_RETRY_DELAY_MS)
        }
        if (dir.exists()) {
            deleteRecursivelySafe(dir)
            check(!dir.exists()) {
                "Cannot delete ${dir.absolutePath} after $DELETE_MAX_RETRIES attempts. Is a process locking files?"
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun killProcessesIn(
        dir: File,
        logger: NucleusLogger,
    ) {
        if (!System.getProperty("os.name", "").contains("Windows", ignoreCase = true)) return
        try {
            val dirPath = dir.absolutePath.lowercase()
            ProcessHandle.allProcesses().forEach { ph ->
                val cmd =
                    ph
                        .info()
                        .command()
                        .orElse(null)
                        ?.lowercase() ?: return@forEach
                if (cmd.startsWith(dirPath)) {
                    logger.info("Killing process ${ph.pid()} ($cmd)")
                    ph.destroyForcibly()
                }
            }
            dir
                .listFiles()
                ?.filter { it.extension.equals("exe", ignoreCase = true) }
                ?.forEach { exe ->
                    runCatching { Runtime.getRuntime().exec(arrayOf("taskkill", "/F", "/IM", exe.name)).waitFor() }
                }
            Thread.sleep(DELETE_RETRY_DELAY_MS)
        } catch (e: Exception) {
            logger.warn("Failed to kill locked processes: ${e.message}")
        }
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private object InstallerMacSigningHelper {
    fun createMacSigner(
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        sandboxed: Boolean,
        services: PackagingServices,
    ): MacSigner? {
        if (request.targetOs != TargetOs.MacOS) return null
        return if (dist.macOS.signing.sign) {
            val validated =
                validateMacOSSigningSettings(
                    signing = dist.macOS.signing,
                    bundleID = dist.macOS.bundleID,
                    appStore = sandboxed,
                    keychainSearchDirs =
                        request.keychainSearchDirs.ifEmpty {
                            listOfNotNull(request.projectDir)
                        },
                    targetOs = OS.MacOS,
                )
            MacSignerImpl(validated, services.processExecutor)
        } else {
            NoCertificateSigner(services.processExecutor, request.targetArch.toInternalArch())
        }
    }

    @Suppress("LongParameterList")
    fun ensureMacSigning(
        workingAppDir: File,
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        sandboxed: Boolean,
        macSigner: MacSigner?,
        executableName: String,
        services: PackagingServices,
    ) {
        if (request.targetOs != TargetOs.MacOS || !workingAppDir.isDirectory) return
        val appEntitlements = resolveEntitlements(dist, request, sandboxed, runtime = false)
        val runtimeEntitlements = resolveEntitlements(dist, request, sandboxed, runtime = true)
        val provisioningProfile =
            dist.macOS.provisioningProfile
                ?.takeIf { it.isNotBlank() }
                ?.let { resolveProjectRel(request.projectDir, it) }

        if (request.targetFormat == TargetFormat.Pkg && sandboxed) {
            resignAppForAppStorePkg(
                appDir = workingAppDir,
                dist = dist,
                request = request,
                macSigner = macSigner,
                appEntitlements = appEntitlements,
                runtimeEntitlements = runtimeEntitlements,
                provisioningProfile = provisioningProfile,
                executableName = executableName,
                services = services,
            )
            return
        }

        if (macSigner != null && macSigner.settings != null) {
            resignApp(
                appDir = workingAppDir,
                label = "${request.targetFormat.name} format",
                dist = dist,
                request = request,
                macSigner = macSigner,
                appEntitlements = appEntitlements,
                runtimeEntitlements = runtimeEntitlements,
                provisioningProfile = provisioningProfile,
                executableName = executableName,
                services = services,
            )
            return
        }

        services.logger.info("Applying ad-hoc code signature to macOS app before electron-builder packaging")
        val res =
            services.processExecutor.exec(
                command = listOf("codesign", "--force", "--deep", "--sign", "-", workingAppDir.absolutePath),
                workingDir = null,
                environment = emptyMap(),
            )
        check(res.succeeded) { "codesign ad-hoc signing failed (exit=${res.exitCode}): ${res.output.trim()}" }

        if (macSigner != null && request.targetArch == TargetArch.Arm64 && dist.macOS.appExtensions.isNotEmpty()) {
            signAppExtensions(workingAppDir, dist, request, macSigner)
            macSigner.sign(workingAppDir, appEntitlements, forceEntitlements = true)
        }
        services.logger.info("Ad-hoc signature applied successfully")
    }

    fun pkgInstallerSigningEnv(
        targetFormat: TargetFormat,
        targetOs: TargetOs,
        sandboxed: Boolean,
        macSigner: MacSigner?,
    ): Map<String, String> {
        if (targetOs != TargetOs.MacOS || targetFormat != TargetFormat.Pkg || sandboxed) return emptyMap()
        val keychain = macSigner?.settings?.keychain ?: return emptyMap()
        return mapOf("CSC_KEYCHAIN" to keychain.absolutePath)
    }

    fun signPkgInstaller(
        outputDir: File,
        targetOs: TargetOs,
        sandboxed: Boolean,
        macSigner: MacSigner?,
        services: PackagingServices,
    ) {
        if (targetOs != TargetOs.MacOS || !sandboxed) return
        val settings = macSigner?.settings ?: return
        val installerIdentity = "3rd Party Mac Developer Installer: ${settings.bareIdentityName}"
        val pkgFile =
            outputDir.listFiles()?.firstOrNull { it.isFile && it.extension == "pkg" }
                ?: run {
                    services.logger.warn("No .pkg file found in output directory; skipping PKG signing")
                    return
                }
        services.logger.info("Signing PKG installer for App Store: ${pkgFile.name}")
        services.logger.info("Using installer identity: $installerIdentity")

        val signedPkg = File(outputDir, "${pkgFile.nameWithoutExtension}-signed.pkg")
        val keychainPath = settings.keychain?.absolutePath
        val args =
            buildList {
                add("productsign")
                add("--sign")
                add(installerIdentity)
                if (keychainPath != null) {
                    add("--keychain")
                    add(keychainPath)
                }
                add(pkgFile.absolutePath)
                add(signedPkg.absolutePath)
            }
        val res = services.processExecutor.exec(args, workingDir = null, environment = emptyMap())
        check(res.succeeded) { "productsign failed (exit=${res.exitCode}): ${res.output.trim()}" }
        pkgFile.delete()
        signedPkg.renameTo(pkgFile)
        services.logger.lifecycle("Signed PKG installer: ${pkgFile.name}")
    }

    fun verifyDeveloperIdPkgSignature(
        outputDir: File,
        targetOs: TargetOs,
        sandboxed: Boolean,
        macSigner: MacSigner?,
        services: PackagingServices,
    ) {
        if (targetOs != TargetOs.MacOS || sandboxed) return
        val settings = macSigner?.settings ?: return
        val pkgFile = outputDir.listFiles()?.firstOrNull { it.isFile && it.extension == "pkg" } ?: return
        val res =
            services.processExecutor.exec(
                command = listOf("/usr/sbin/pkgutil", "--check-signature", pkgFile.absolutePath),
                workingDir = null,
                environment = emptyMap(),
            )
        val output = res.output
        if (output.contains("no signature")) {
            val keychainHint = settings.keychain?.let { " in keychain ${it.absolutePath}" }.orEmpty()
            error(
                "${pkgFile.name} is not signed: electron-builder found no \"Developer ID Installer\" " +
                    "certificate matching '${settings.bareIdentityName}'$keychainHint. Import the " +
                    "Developer ID Installer certificate of the same team, or set " +
                    "macOS { pkg { appStore = true } } for the Mac App Store channel.\n$output",
            )
        }
        if (!res.succeeded) {
            services.logger.warn(
                "${pkgFile.name} carries a signature that pkgutil could not validate. " +
                    "Check the certificate chain (expiry, Apple WWDR intermediate).\n$output",
            )
            return
        }
        services.logger.lifecycle("Verified Developer ID signature of ${pkgFile.name}")
    }

    private fun resolveEntitlements(
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        sandboxed: Boolean,
        runtime: Boolean,
    ): File {
        val explicit = if (runtime) request.macRuntimeEntitlementsFile else request.macEntitlementsFile
        if (explicit != null) return explicit
        val fromConfig = if (runtime) dist.macOS.runtimeEntitlementsFile else dist.macOS.entitlementsFile
        if (!fromConfig.isNullOrBlank()) return resolveProjectRel(request.projectDir, fromConfig)
        val resPath =
            when {
                sandboxed && runtime -> NucleusBundledResources.DEFAULT_SANDBOX_RUNTIME_ENTITLEMENTS
                sandboxed -> NucleusBundledResources.DEFAULT_SANDBOX_ENTITLEMENTS
                else -> NucleusBundledResources.DEFAULT_ENTITLEMENTS
            }
        return NucleusBundledResources.extractTo(
            resPath,
            request.outputDir.resolve(".nucleus-entitlements/$resPath"),
        )
    }

    @Suppress("LongParameterList")
    private fun resignApp(
        appDir: File,
        label: String,
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        macSigner: MacSigner?,
        appEntitlements: File?,
        runtimeEntitlements: File?,
        provisioningProfile: File?,
        executableName: String,
        services: PackagingServices,
    ): File? {
        if (macSigner == null) return appEntitlements
        services.logger.info("Re-signing macOS app after .cfg modification for $label")

        val runtimeDir = appDir.resolve("Contents/runtime")
        if (runtimeDir.exists()) {
            runtimeDir.walk().forEach { file ->
                val path = file.toPath()
                if (path.isRegularFile(LinkOption.NOFOLLOW_LINKS) &&
                    (path.isExecutable() || file.name.isDylibPath)
                ) {
                    macSigner.sign(file, runtimeEntitlements)
                }
            }
            macSigner.sign(runtimeDir, runtimeEntitlements, forceEntitlements = true)
        }

        val frameworksDir = appDir.resolve("Contents/Frameworks")
        if (frameworksDir.exists()) {
            frameworksDir.walk().forEach { file ->
                val path = file.toPath()
                if (path.isRegularFile(LinkOption.NOFOLLOW_LINKS) && file.name.isDylibPath) {
                    macSigner.sign(file, appEntitlements)
                }
            }
        }

        val macOsDir = appDir.resolve("Contents/MacOS")
        if (macOsDir.exists()) {
            val mainBinary = macOsDir.resolve(executableName)
            macOsDir.walk().forEach { file ->
                if (file == mainBinary) return@forEach
                val path = file.toPath()
                if (path.isRegularFile(LinkOption.NOFOLLOW_LINKS) &&
                    (path.isExecutable() || file.name.isDylibPath)
                ) {
                    macSigner.sign(file, appEntitlements)
                }
            }
        }

        signAppExtensions(appDir, dist, request, macSigner)

        val bundleEntitlements =
            MacAppLinks.bundleEntitlements(
                declaredHosts = dist.appLinks,
                appDir = appDir,
                entitlements = appEntitlements,
                provisioningProfile = provisioningProfile,
                signed = macSigner.settings != null,
                processExecutor = services.processExecutor,
                logger = services.logger,
                workDir = request.outputDir.resolve(".nucleus-signing"),
            )
        macSigner.sign(appDir, bundleEntitlements, forceEntitlements = true)
        return bundleEntitlements
    }

    private fun signAppExtensions(
        appDir: File,
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        signer: MacSigner,
    ) {
        val plugInsDir = appDir.resolve("Contents/PlugIns")
        for (extension in dist.macOS.appExtensions) {
            val appexSource = resolveProjectRel(request.projectDir, extension.path)
            val appex = plugInsDir.resolve(appexSource.name)
            if (appex.exists()) {
                val extEntitlements =
                    extension.entitlementsFile?.takeIf { it.isNotBlank() }?.let {
                        resolveProjectRel(request.projectDir, it)
                    }
                signBundleInsideOut(appex, extEntitlements, signer)
            }
        }
    }

    private fun signBundleInsideOut(
        bundle: File,
        entitlements: File?,
        signer: MacSigner,
    ) {
        val frameworks = bundle.resolve("Contents/Frameworks")
        if (frameworks.exists()) {
            frameworks.walk().forEach { file ->
                val path = file.toPath()
                if (path.isRegularFile(LinkOption.NOFOLLOW_LINKS) &&
                    (path.isExecutable() || file.name.isDylibPath)
                ) {
                    signer.sign(file, entitlements)
                }
            }
        }
        signer.sign(bundle, entitlements, forceEntitlements = true)
    }

    @Suppress("LongParameterList")
    private fun resignAppForAppStorePkg(
        appDir: File,
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        macSigner: MacSigner?,
        appEntitlements: File?,
        runtimeEntitlements: File?,
        provisioningProfile: File?,
        executableName: String,
        services: PackagingServices,
    ) {
        val resolvedEntitlements =
            resignApp(
                appDir = appDir,
                label = "App Store PKG format",
                dist = dist,
                request = request,
                macSigner = macSigner,
                appEntitlements = appEntitlements,
                runtimeEntitlements = runtimeEntitlements,
                provisioningProfile = provisioningProfile,
                executableName = executableName,
                services = services,
            )
        val signer = macSigner ?: return
        val bundleEntitlements = augmentEntitlementsForAppStore(resolvedEntitlements, signer.settings, services.logger)
        signer.sign(appDir, bundleEntitlements ?: resolvedEntitlements, forceEntitlements = true)
    }

    private fun augmentEntitlementsForAppStore(
        entitlements: File?,
        settings: ValidatedMacOSSigningSettings?,
        logger: NucleusLogger,
    ): File? {
        if (entitlements == null || settings == null) return null
        val teamId = settings.teamID
        if (teamId == null) {
            logger.warn(
                "Cannot extract team ID from signing identity '${settings.identity}'. " +
                    "Add com.apple.application-identifier to your entitlements manually.",
            )
            return entitlements
        }
        val appIdentifier = "$teamId.${settings.bundleID}"
        val content = entitlements.readText()
        if (content.contains("com.apple.application-identifier")) return entitlements
        logger.info("Injecting application-identifier ($appIdentifier) into entitlements for App Store")
        val additions =
            """
            |    <key>com.apple.application-identifier</key>
            |    <string>$appIdentifier</string>
            |    <key>com.apple.developer.team-identifier</key>
            |    <string>$teamId</string>
            """.trimMargin()
        val augmented = content.replace("</dict>", "$additions\n</dict>")
        val tempFile = File.createTempFile("entitlements-appstore-", ".plist")
        tempFile.deleteOnExit()
        tempFile.writeText(augmented)
        return tempFile
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private object InstallerDmgHelper {
    private const val PERCENT = 100.0

    fun prepareDmgBackground(
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        logger: NucleusLogger,
    ): Triple<File?, Int?, Int?> {
        if (request.targetOs != TargetOs.MacOS || request.targetFormat != TargetFormat.Dmg) {
            return Triple(null, null, null)
        }
        val bgPath = dist.macOS.dmg.background?.takeIf { it.isNotBlank() } ?: return Triple(null, null, null)
        val bgFile = resolveProjectRel(request.projectDir, bgPath)
        val processedBg = padDmgBackgroundForTitleBar(bgFile, request.outputDir.resolve("dmg-assets"), logger)
        val dims = readImageDimensions(processedBg)
        return Triple(processedBg, dims?.first, dims?.second?.let { it + MACOS_DMG_TITLE_BAR_HEIGHT })
    }

    fun postProcessDmg(
        outputDir: File,
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        publishFlag: String,
        macSigner: MacSigner?,
        services: PackagingServices,
    ) {
        if (request.targetOs != TargetOs.MacOS || request.targetFormat != TargetFormat.Dmg) return
        val recompress = shouldRecompressDmg(dist, services.logger)
        val signing = if (dist.macOS.dmg.sign) dmgSigningSettings(macSigner, services.logger) else null
        if (!recompress && signing == null) return

        if (publishFlag != "never") {
            services.logger.warn(
                "Skipping DMG post-processing (LZMA recompression, signing): electron-builder is " +
                    "publishing inline (publish != never), so the DMG has already been uploaded. Use a " +
                    "separate upload step (publish = never) to get a recompressed, signed DMG.",
            )
            return
        }
        val dmgFiles =
            outputDir.listFiles { f -> f.isFile && f.extension.equals("dmg", ignoreCase = true) }?.toList().orEmpty()
        if (dmgFiles.isEmpty()) {
            services.logger.info("No .dmg artifact found to post-process in ${outputDir.absolutePath}")
            return
        }
        val appBuilder = MacDmgLzma.locateAppBuilder(outputDir, request.targetArch.toInternalArch())
        if (appBuilder == null) {
            services.logger.info("app-builder not found in npm cache; blockmaps will be dropped after post-processing")
        }
        for (dmg in dmgFiles) {
            if (recompress) recompressSingleDmg(dmg, services)
            signing?.let { signDmg(dmg, it, services) }
            refreshDmgMetadata(dmg, appBuilder, services)
            verifyDmg(dmg, services)
        }
    }

    private fun shouldRecompressDmg(
        dist: DistributionsConfig,
        logger: NucleusLogger,
    ): Boolean {
        if (dist.compressionLevel != CompressionLevel.Ultra) return false
        dist.macOS.dmg.format?.let {
            logger.info("Skipping LZMA DMG recompression: an explicit dmg.format=$it is set")
            return false
        }
        if (!MacDmgLzma.isUlmoCompatible(dist.macOS.minimumSystemVersion)) {
            logger.lifecycle(
                "Skipping LZMA (ULMO) DMG recompression: minimumSystemVersion " +
                    "'${dist.macOS.minimumSystemVersion}' predates macOS 10.15. Keeping bzip2 (UDBZ).",
            )
            return false
        }
        return true
    }

    private fun dmgSigningSettings(
        macSigner: MacSigner?,
        logger: NucleusLogger,
    ): ValidatedMacOSSigningSettings? {
        val settings = macSigner?.settings
        if (settings == null) {
            logger.warn(
                "dmg.sign = true but no signing identity is configured " +
                    "(macOS { signing { sign = true; identity = \"…\" } }): the DMG is left unsigned.",
            )
        }
        return settings
    }

    private fun recompressSingleDmg(
        dmg: File,
        services: PackagingServices,
    ) {
        val sizeBefore = dmg.length()
        val recompressed = File(dmg.parentFile, "${dmg.nameWithoutExtension}.ulmo.dmg")
        if (recompressed.exists()) recompressed.delete()
        services.logger.lifecycle("Recompressing ${dmg.name} with LZMA (ULMO)…")
        val res =
            services.processExecutor.exec(
                listOf(
                    "hdiutil",
                    "convert",
                    dmg.absolutePath,
                    "-format",
                    "ULMO",
                    "-o",
                    recompressed.absolutePath,
                    "-quiet",
                ),
                workingDir = null,
                environment = emptyMap(),
            )
        check(res.succeeded && recompressed.isFile) {
            "LZMA recompression failed for ${dmg.name}: ${res.output}"
        }
        check(dmg.delete()) { "Could not replace original DMG: ${dmg.absolutePath}" }
        if (!recompressed.renameTo(dmg)) {
            recompressed.copyTo(dmg, overwrite = true)
            recompressed.delete()
        }
        val sizeAfter = dmg.length()
        val savedPct = if (sizeBefore > 0) (sizeBefore - sizeAfter) * PERCENT / sizeBefore else 0.0
        services.logger.lifecycle(
            String.format(
                Locale.ROOT,
                "LZMA recompression: %s  %,d → %,d bytes (−%.1f%%)",
                dmg.name,
                sizeBefore,
                sizeAfter,
                savedPct,
            ),
        )
    }

    private fun signDmg(
        dmg: File,
        settings: ValidatedMacOSSigningSettings,
        services: PackagingServices,
    ) {
        services.logger.lifecycle("Signing ${dmg.name} with '${settings.fullDeveloperID}'")
        val args =
            buildList {
                add("codesign")
                add("--force")
                add("--timestamp")
                add("--sign")
                add(settings.fullDeveloperID)
                settings.keychain?.let {
                    add("--keychain")
                    add(it.absolutePath)
                }
                add(dmg.absolutePath)
            }
        val res = services.processExecutor.exec(args, workingDir = null, environment = emptyMap())
        check(res.succeeded) { "codesign failed on ${dmg.name}: ${res.output}" }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun refreshDmgMetadata(
        dmg: File,
        appBuilder: File?,
        services: PackagingServices,
    ) {
        val blockmap = File(dmg.parentFile, "${dmg.name}.blockmap")
        var newBlockMapSize: Long? = null
        if (appBuilder != null) {
            try {
                val res =
                    services.processExecutor.exec(
                        listOf(
                            appBuilder.absolutePath,
                            "blockmap",
                            "--input",
                            dmg.absolutePath,
                            "--output",
                            blockmap.absolutePath,
                        ),
                        workingDir = null,
                        environment = emptyMap(),
                    )
                if (res.succeeded && blockmap.isFile) {
                    newBlockMapSize = blockmap.length()
                } else {
                    services.logger.warn(
                        "Failed to regenerate blockmap for ${dmg.name}: ${res.output}. Dropping stale blockmap.",
                    )
                    blockmap.delete()
                }
            } catch (e: Exception) {
                services.logger.warn(
                    "Failed to regenerate blockmap for ${dmg.name}: ${e.message}. Dropping stale blockmap.",
                )
                blockmap.delete()
            }
        } else if (blockmap.exists()) {
            blockmap.delete()
        }

        val newHash = UpdateYmlChecksums.sha512Base64(dmg)
        val newSize = dmg.length()
        val ymls =
            dmg.parentFile.listFiles { f -> f.isFile && (f.extension == "yml" || f.extension == "yaml") } ?: return
        for (yml in ymls) {
            val content = yml.readText()
            if (!content.contains(dmg.name)) continue
            val updated = UpdateYmlChecksums.updateYamlEntry(content, dmg.name, newHash, newSize, newBlockMapSize)
            if (updated != content) {
                yml.writeText(updated)
                services.logger.lifecycle("Updated auto-update manifest ${yml.name} for ${dmg.name}")
            }
        }
    }

    private fun verifyDmg(
        dmg: File,
        services: PackagingServices,
    ) {
        val res = services.processExecutor.exec(listOf("hdiutil", "verify", dmg.absolutePath), null, emptyMap())
        check(res.succeeded) { "hdiutil verify failed for ${dmg.name}: ${res.output}" }
    }
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private object InstallerMetadataHelper {
    @Suppress("LongParameterList")
    fun exportPackagingMetadata(
        outputDir: File,
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        packageName: String,
        executableName: String,
        macBundleName: String?,
        macSigner: MacSigner?,
        logger: NucleusLogger,
    ) {
        when (request.targetOs) {
            TargetOs.Windows -> exportWindowsSigningMetadata(outputDir, dist, request.projectDir, logger)
            TargetOs.MacOS ->
                exportMacOSPackagingMetadata(
                    outputDir = outputDir,
                    dist = dist,
                    request = request,
                    packageName = packageName,
                    executableName = executableName,
                    macBundleName = macBundleName,
                    macSigner = macSigner,
                    logger = logger,
                )
            TargetOs.Linux -> Unit
        }
    }

    private fun exportWindowsSigningMetadata(
        outputDir: File,
        dist: DistributionsConfig,
        projectDir: File?,
        logger: NucleusLogger,
    ) {
        val signing = dist.windows.signing
        if (!signing.enabled) return
        val certFile =
            signing.certificateFile
                ?.takeIf { it.isNotBlank() }
                ?.let { resolveProjectRel(projectDir, it).absolutePath }
        val metadata =
            buildString {
                appendLine("{")
                appendLine("  \"enabled\": true,")
                val certJson = certFile?.let { "\"${it.replace("\\", "\\\\")}\"" } ?: "null"
                appendLine("  \"certificateFile\": $certJson,")
                appendLine("  \"algorithm\": \"${signing.algorithm.id}\",")
                appendLine("  \"timestampServer\": ${signing.timestampServer?.let { "\"$it\"" } ?: "null"}")
                appendLine("}")
            }
        val metadataFile = File(outputDir, "signing-metadata.json")
        metadataFile.writeText(metadata)
        logger.info("Exported signing metadata to: ${metadataFile.absolutePath}")
    }

    @Suppress("LongParameterList")
    private fun exportMacOSPackagingMetadata(
        outputDir: File,
        dist: DistributionsConfig,
        request: PackageInstallerRequest,
        packageName: String,
        executableName: String,
        macBundleName: String?,
        macSigner: MacSigner?,
        logger: NucleusLogger,
    ) {
        val mac = dist.macOS
        val appId =
            CoreElectronBuilderPackaging.resolveAppId(
                targetOS = OS.MacOS,
                macBundleId = mac.bundleID,
                fallbackPackageName = dist.packageName ?: packageName,
            )
        val sign = macSigner?.settings != null || mac.signing.sign
        val dmg = mac.dmg
        val assetsDir = File(outputDir, "dmg-assets")
        val dmgBackground =
            dmg.background?.takeIf { it.isNotBlank() }?.let { bgPath ->
                val bgFile = resolveProjectRel(request.projectDir, bgPath)
                val padded = padDmgBackgroundForTitleBar(bgFile, assetsDir, logger)
                copyDmgAsset(padded, assetsDir, "background", logger)
            }
        val dmgBadgeIcon =
            copyDmgAsset(
                dmg.badgeIcon?.takeIf { it.isNotBlank() }?.let { resolveProjectRel(request.projectDir, it) },
                assetsDir,
                "badge-icon",
                logger,
            )
        val dmgIcon =
            copyDmgAsset(
                dmg.icon?.takeIf { it.isNotBlank() }?.let { resolveProjectRel(request.projectDir, it) },
                assetsDir,
                "icon",
                logger,
            )
        val resolvedProductName =
            CoreElectronBuilderPackaging.resolveProductName(
                targetOS = OS.MacOS,
                macBundleName = macBundleName,
                executableName = executableName,
                appName = dist.appName,
                packageName = dist.packageName,
            )

        val metadata =
            buildString {
                appendLine("{")
                appendLine("  \"productName\": ${jsonStr(resolvedProductName)},")
                appendLine("  \"appId\": ${jsonStr(appId)},")
                appendLine("  \"copyright\": ${jsonStr(dist.copyright)},")
                appendLine("  \"artifactName\": ${jsonStr(dist.artifactName)},")
                appendLine("  \"compression\": ${jsonStr(dist.compressionLevel?.id)},")
                appendLine("  \"category\": ${jsonStr(mac.appCategory)},")
                appendLine("  \"minimumSystemVersion\": ${jsonStr(mac.minimumSystemVersion)},")
                appendLine("  \"sign\": $sign,")
                appendLine("  \"installLocation\": ${jsonStr(mac.installationPath)},")
                appendLine("  \"dmg\": {")
                appendLine("    \"sign\": ${dmg.sign},")
                appendLine("    \"background\": ${jsonStr(dmgBackground)},")
                appendLine("    \"backgroundColor\": ${jsonStr(dmg.backgroundColor)},")
                appendLine("    \"badgeIcon\": ${jsonStr(dmgBadgeIcon)},")
                appendLine("    \"icon\": ${jsonStr(dmgIcon)},")
                appendLine("    \"iconSize\": ${dmg.iconSize ?: "null"},")
                appendLine("    \"iconTextSize\": ${dmg.iconTextSize ?: "null"},")
                appendLine("    \"title\": ${jsonStr(dmg.title)},")
                appendLine("    \"format\": ${jsonStr(dmg.format?.id)},")
                appendLine("    \"windowX\": ${dmg.window.x ?: "null"},")
                appendLine("    \"windowY\": ${dmg.window.y ?: "null"},")
                appendLine("    \"windowWidth\": ${dmg.window.width ?: "null"},")
                appendLine("    \"windowHeight\": ${dmg.window.height ?: "null"},")
                appendLine("    \"contents\": [")
                for ((index, entry) in dmg.contents.withIndex()) {
                    val comma = if (index < dmg.contents.size - 1) "," else ""
                    val parts =
                        buildList {
                            add("\"x\": ${entry.x}")
                            add("\"y\": ${entry.y}")
                            entry.type?.let { add("\"type\": \"${it.id}\"") }
                            entry.name?.let { add("\"name\": ${jsonStr(it)}") }
                            entry.path?.let { add("\"path\": ${jsonStr(it)}") }
                        }
                    appendLine("      {${parts.joinToString(", ")}}$comma")
                }
                appendLine("    ]")
                appendLine("  }")
                appendLine("}")
            }
        val metadataFile = File(outputDir, "packaging-metadata.json")
        metadataFile.writeText(metadata)
        logger.info("Exported macOS packaging metadata to: ${metadataFile.absolutePath}")
    }

    private fun copyDmgAsset(
        source: File?,
        assetsDir: File,
        baseName: String,
        logger: NucleusLogger,
    ): String? {
        if (source == null || !source.isFile) return null
        assetsDir.mkdirs()
        val dest = File(assetsDir, "$baseName.${source.extension}")
        if (source.canonicalPath != dest.canonicalPath) {
            source.copyTo(dest, overwrite = true)
            logger.info("Copied DMG asset: ${source.absolutePath} → ${dest.absolutePath}")
        }
        return "dmg-assets/${dest.name}"
    }

    private fun jsonStr(value: String?): String = CoreJson.toJson(value)
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun isLinuxSilentUpdateEnabled(
    dist: DistributionsConfig,
    targetFormat: TargetFormat,
    targetOs: TargetOs,
    logger: NucleusLogger,
): Boolean {
    if (targetOs != TargetOs.Linux) return false
    if (targetFormat != TargetFormat.Deb && targetFormat != TargetFormat.Rpm) return false
    val signing = dist.linux.signing
    if (!signing.silentUpdate) return false
    if (!signing.enabled) {
        logger.warn("linux.signing.silentUpdate requires linux.signing.enabled = true; ignoring silentUpdate")
        return false
    }
    if (signing.keyId.isNullOrBlank()) {
        logger.warn("linux.signing.silentUpdate requires a signing.keyId; ignoring silentUpdate")
        return false
    }
    return true
}

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun resolvePackageName(
    dist: DistributionsConfig,
    targetOs: TargetOs,
    fallbackPackageName: String,
): String =
    when (targetOs) {
        TargetOs.Linux -> dist.linux.packageName
        TargetOs.MacOS -> dist.macOS.packageName
        TargetOs.Windows -> dist.windows.packageName
    }?.takeIf { it.isNotBlank() }
        ?: dist.packageName?.takeIf { it.isNotBlank() }
        ?: dist.appName?.let(::sanitizeFileName)
        ?: fallbackPackageName

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun defaultExecutableName(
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
private fun resolveFormatVersion(
    dist: DistributionsConfig,
    format: TargetFormat,
): String? =
    when (format) {
        TargetFormat.Deb -> dist.linux.debPackageVersion ?: dist.linux.packageVersion
        TargetFormat.Rpm -> dist.linux.rpmPackageVersion ?: dist.linux.packageVersion
        TargetFormat.Pacman -> dist.linux.pacmanPackageVersion ?: dist.linux.packageVersion
        TargetFormat.Dmg -> dist.macOS.dmgPackageVersion ?: dist.macOS.packageVersion
        TargetFormat.Pkg -> dist.macOS.pkgPackageVersion ?: dist.macOS.packageVersion
        TargetFormat.Exe, TargetFormat.Nsis, TargetFormat.NsisWeb ->
            dist.windows.exePackageVersion ?: dist.windows.packageVersion
        TargetFormat.Msi -> dist.windows.msiPackageVersion ?: dist.windows.packageVersion
        else ->
            when (format.targetOS) {
                OS.Linux -> dist.linux.packageVersion
                OS.MacOS -> dist.macOS.packageVersion
                OS.Windows -> dist.windows.packageVersion
            }
    }?.takeIf { it.isNotBlank() }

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

@OptIn(ExperimentalNucleusPackagingApi::class)
private fun resolvePublishFlag(
    dist: DistributionsConfig,
    publishModeOverride: PublishMode?,
    envOverride: String?,
    logger: NucleusLogger,
): String {
    val publish = dist.publish
    val anyProviderEnabled = publish.github.enabled || publish.s3.enabled || publish.generic.enabled
    val flag =
        UpdateYmlPublish.resolvePublishFlag(
            anyProviderEnabled = anyProviderEnabled,
            envValue = envOverride ?: System.getenv(UpdateYmlPublish.PUBLISH_MODE_ENV),
            propValue = publishModeOverride?.id,
            dslValue = publish.publishMode.id,
        )
    logger.info("Resolved electron-builder publish mode: $flag")
    return flag
}

private object InstallerEnvHelpers {
    fun isolatedCacheEnv(outputDir: File): Map<String, String> {
        val cacheDir = File(outputDir, ".npm-cache").apply { mkdirs() }
        val prefixDir =
            File(outputDir, ".npm-prefix").apply {
                mkdirs()
                File(this, "lib").mkdirs()
            }
        val ebCacheDir = File(outputDir, ".electron-builder-cache").apply { mkdirs() }
        val userNpmrc = File(outputDir, ".npmrc-user").apply { if (!exists()) createNewFile() }
        val globalNpmrc = File(outputDir, ".npmrc-global").apply { if (!exists()) createNewFile() }
        return mapOf(
            "NPM_CONFIG_CACHE" to cacheDir.absolutePath,
            "NPM_CONFIG_PREFIX" to prefixDir.absolutePath,
            "NPM_CONFIG_USERCONFIG" to userNpmrc.absolutePath,
            "NPM_CONFIG_GLOBALCONFIG" to globalNpmrc.absolutePath,
            "NPM_CONFIG_UPDATE_NOTIFIER" to "false",
            "ELECTRON_BUILDER_CACHE" to ebCacheDir.absolutePath,
        )
    }

    fun resolveElectronBuilderEnvironment(
        targetFormat: TargetFormat,
        targetOs: TargetOs,
        targetArch: TargetArch,
        logger: NucleusLogger,
    ): Map<String, String> {
        val env = mutableMapOf<String, String>()
        if (targetOs == TargetOs.MacOS) {
            env["CSC_IDENTITY_AUTO_DISCOVERY"] = "false"
        }
        if (targetOs == TargetOs.Windows &&
            System.getenv("SIGNTOOL_PATH").isNullOrBlank() &&
            System.getenv("WINDOWS_SIGNTOOL_PATH").isNullOrBlank()
        ) {
            val archId = if (targetArch == TargetArch.Arm64) "arm64" else "x64"
            val signToolPath = WindowsKitsLocator.locateSignTool(archId)?.absolutePath
            if (signToolPath != null) {
                logger.info("Using Windows SDK SignTool: $signToolPath")
                env["SIGNTOOL_PATH"] = signToolPath
                env["WINDOWS_SIGNTOOL_PATH"] = signToolPath
            }
        }
        if (targetOs == TargetOs.Linux && targetFormat == TargetFormat.Snap) {
            env["SNAPCRAFT_BUILD_ENVIRONMENT"] = "host"
        }
        return env
    }

    fun cleanupBuildTemporaries(
        outputDir: File,
        ebConfigFile: File,
        afterInstall: File?,
        afterRemove: File?,
        nsisInclude: File?,
        cleanToolDir: Boolean,
        logger: NucleusLogger,
    ) {
        val dirs =
            buildList {
                add(".app-image")
                add(".npm-cache")
                add(".npm-prefix")
                add(".electron-builder-cache")
                add(".nucleus-icons")
                add(".nucleus-signing")
                add(".nucleus-entitlements")
                add("widgets")
                add("build")
                if (cleanToolDir) add(CoreElectronBuilderPackaging.ELECTRON_BUILDER_TOOL_DIR_NAME)
            }
        for (dirName in dirs) {
            val dir = outputDir.resolve(dirName)
            if (dir.isDirectory) {
                deleteRecursivelySafe(dir)
                if (dir.exists()) logger.warn("Failed to delete build temporary ${dir.absolutePath}")
            }
        }
        ebConfigFile.delete()
        afterInstall?.delete()
        afterRemove?.delete()
        nsisInclude?.delete()
        outputDir.resolve(".npmrc-user").delete()
        outputDir.resolve(".npmrc-global").delete()
        outputDir.resolve("appx-extensions.xml").delete()
        outputDir.resolve("package.json").delete()
        outputDir.resolve("builder-debug.yml").delete()
        outputDir.resolve("builder-effective-config.yaml").delete()
        outputDir.resolve(".nucleus-default-icon.ico").delete()
    }
}

private fun listPackagedArtifacts(outputDir: File): List<File> =
    outputDir
        .listFiles { f ->
            f.isFile &&
                !f.name.startsWith(".") &&
                f.name != "package.json" &&
                f.name != "signing-metadata.json" &&
                f.name != "packaging-metadata.json" &&
                !f.name.endsWith(".yml") &&
                !f.name.endsWith(".yaml") &&
                !f.name.endsWith(".blockmap") &&
                !f.name.endsWith(".pub.asc") &&
                !f.name.endsWith(".asc")
        }?.sortedBy { it.name }
        .orEmpty()

private fun resolveProjectRel(
    projectDir: File?,
    path: String,
): File = if (projectDir != null) resolvePath(projectDir, path) else File(path)
