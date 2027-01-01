/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.dsl.CompressionLevel
import dev.nucleusframework.desktop.application.dsl.JvmApplicationDistributions
import dev.nucleusframework.desktop.application.dsl.MacAppExtension
import dev.nucleusframework.desktop.application.dsl.MacOSSigningSettings
import dev.nucleusframework.desktop.application.dsl.PolkitActionDefinition
import dev.nucleusframework.desktop.application.dsl.ReleaseChannel
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.UpdateYmlChecksums
import dev.nucleusframework.desktop.application.internal.UpdateYmlPublish
import dev.nucleusframework.desktop.application.internal.UpdateYmlGenerator
import dev.nucleusframework.desktop.application.internal.AotJarTimestamps
import dev.nucleusframework.desktop.application.internal.AppLinkHosts
import dev.nucleusframework.desktop.application.internal.AppXAppLinks
import dev.nucleusframework.desktop.application.internal.AppXLogo
import dev.nucleusframework.desktop.application.internal.WindowsWidgetsPackaging
import dev.nucleusframework.desktop.application.internal.electronbuilder.AppXManifestFiles
import dev.nucleusframework.desktop.application.internal.FlathubChecks
import dev.nucleusframework.desktop.application.internal.FlathubRepository
import dev.nucleusframework.desktop.application.internal.FlathubSpec
import dev.nucleusframework.desktop.application.internal.LinuxSigner
import dev.nucleusframework.desktop.application.internal.LinuxPolkitActions
import dev.nucleusframework.desktop.application.internal.LinuxUpdateHelper
import dev.nucleusframework.desktop.application.internal.MacPkgScripts
import dev.nucleusframework.desktop.application.internal.MacDmgLzma
import dev.nucleusframework.desktop.application.internal.MacAppLinks
import dev.nucleusframework.desktop.application.internal.MacSigner
import dev.nucleusframework.desktop.application.internal.MacSignerImpl
import dev.nucleusframework.desktop.application.internal.NodeToolchainProvisioner
import dev.nucleusframework.desktop.application.internal.NodeToolchainRequest
import dev.nucleusframework.desktop.application.internal.NucleusProperties
import dev.nucleusframework.desktop.application.internal.NoCertificateSigner
import dev.nucleusframework.desktop.application.internal.WindowsAppImageSigner
import dev.nucleusframework.desktop.application.internal.WindowsKitsLocator
import dev.nucleusframework.desktop.application.internal.electronbuilder.ElectronBuilderConfigGenerator
import dev.nucleusframework.desktop.application.internal.electronbuilder.ElectronBuilderInvocation
import dev.nucleusframework.desktop.application.internal.electronbuilder.ElectronBuilderToolManager
import dev.nucleusframework.desktop.application.internal.electronbuilder.NodeJsDetector
import dev.nucleusframework.desktop.application.internal.files.isDylibPath
import dev.nucleusframework.desktop.application.internal.MACOS_DMG_TITLE_BAR_HEIGHT
import dev.nucleusframework.desktop.application.internal.padDmgBackgroundForTitleBar
import dev.nucleusframework.desktop.application.internal.readImageDimensions
import dev.nucleusframework.desktop.application.internal.readIconImage
import dev.nucleusframework.desktop.application.internal.WindowsHotUpdateLayout
import dev.nucleusframework.desktop.application.internal.WindowsHotUpdateNsis
import dev.nucleusframework.desktop.application.internal.sanitizeFileName
import dev.nucleusframework.desktop.application.internal.updateExecutableTypeInAppImage
import dev.nucleusframework.desktop.application.internal.writeAppXAssets
import dev.nucleusframework.desktop.application.internal.validation.ValidatedMacOSSigningSettings
import dev.nucleusframework.desktop.application.internal.validation.validate
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.ioFile
import dev.nucleusframework.internal.utils.notNullProperty
import dev.nucleusframework.internal.utils.nullableProperty
import net.coobird.thumbnailator.Thumbnails
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.logging.Logger
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import javax.imageio.ImageIO
import javax.inject.Inject
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile

/**
 * Gradle task that packages a pre-built app-image (from jpackage) using electron-builder.
 *
 * Pipeline:
 *   1. Resolve the platform-specific app directory from the jpackage app-image output.
 *   2. Update the executable type in the app image's .cfg launcher file.
 *   3. Generate an electron-builder YAML configuration from the DSL settings.
 *   4. Provision the pinned electron-builder toolchain (`npm ci --ignore-scripts` against the lock
 *      file embedded in this plugin) and invoke its CLI with `--prepackaged` — see
 *      [dev.nucleusframework.desktop.application.internal.electronbuilder.ElectronBuilderToolManager].
 *   5. Output the final installer/package to [destinationDir].
 */
@DisableCachingByDefault(because = "Depends on external electron-builder tool")
@Suppress("LargeClass", "TooManyFunctions")
abstract class AbstractElectronBuilderPackageTask
    @Inject
    constructor(
        @get:Input val targetFormat: TargetFormat,
    ) : AbstractNucleusTask() {
        /** Packaging constants shared by the electron-builder pipeline. */
        companion object {
            private const val PERCENT = 100.0
            private const val DEFAULT_PACKAGE_VERSION = "1.0.0"
            private val NSIS_FORMATS = setOf(TargetFormat.Nsis, TargetFormat.NsisWeb, TargetFormat.Exe)
            private val LINUX_SIGNED_FORMATS = setOf(TargetFormat.Deb, TargetFormat.Rpm)

            /** The formats whose install scripts can write `/usr/share/polkit-1/actions/`. */
            private val POLKIT_FORMATS = setOf(TargetFormat.Deb, TargetFormat.Rpm, TargetFormat.Pacman)
            internal val CUSTOM_INSTALL_MACRO = Regex("""!macro\s+customInstall\b""")
        }

        @get:InputDirectory
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val appImageRoot: DirectoryProperty = objects.directoryProperty()

        @get:OutputDirectory
        val destinationDir: DirectoryProperty = objects.directoryProperty()

        @get:Input
        val packageName: Property<String> = objects.notNullProperty()

        /**
         * The runtime's `NucleusApp.appId`. On Windows it names the app's data directory under
         * `%APPDATA%` (the one `nucleusApplication` hands to FileKit), which
         * `deleteAppDataOnUninstall` must remove even when electron-builder derives other names —
         * a GraalVM `imageName` that is not the package name.
         */
        @get:Input
        @get:Optional
        val runtimeAppId: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val packageVersion: Property<String> = objects.nullableProperty()

        /**
         * `linux { flathub { } }`, resolved: a Linux `Tar` archive then carries the app's Flathub
         * metadata under `share/`, which the Flathub manifest installs (Flathub wants it upstream).
         */
        @get:Input
        @get:Optional
        val flathubSpec: Property<FlathubSpec> = objects.nullableProperty()

        /** The icon of that metadata: `flathub { iconFile }`, else `linux.iconFile`. */
        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.NONE)
        val flathubIcon: RegularFileProperty = objects.fileProperty()

        @get:Input
        @get:Optional
        val customNodePath: Property<String> = objects.nullableProperty()

        /** Download and cache Node.js instead of requiring one on `PATH`. See `nodejs { }`. */
        @get:Internal
        val nodeAutoDownload: Property<Boolean> = objects.notNullProperty(true)

        /** Node.js version to provision: `"22"`, `"lts"` or a pinned `"22.11.0"`. */
        @get:Internal
        val nodeVersion: Property<String> = objects.notNullProperty("22")

        /** Where provisioned Node.js installations are cached. */
        @get:Internal
        val nodeInstallDir: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val publishMode: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val startupWMClass: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val executableName: Property<String> = objects.nullableProperty()

        /**
         * Name of the macOS `.app` bundle directory, without the `.app` extension.
         *
         * electron-builder's DMG target stages the bundle under `${productFilename}.app` while its
         * ZIP target archives the prepackaged directory as-is, so the two formats only ship the same
         * bundle name when the prepackaged directory is already named after `productFilename`. This
         * task therefore renames its working copy to `<macBundleName>.app` and pins `productName` to
         * the same value, making `basename(prepackaged) == productFilename` hold by construction.
         */
        @get:Input
        @get:Optional
        val macBundleName: Property<String> = objects.nullableProperty()

        @get:Input
        val targetArch: Property<String> =
            objects.notNullProperty<String>().apply {
                set(currentArch.id)
            }

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val linuxIconFile: RegularFileProperty = objects.fileProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val windowsIconFile: RegularFileProperty = objects.fileProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.RELATIVE)
        val linuxAfterInstall: RegularFileProperty = objects.fileProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.RELATIVE)
        val linuxAfterRemove: RegularFileProperty = objects.fileProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.RELATIVE)
        val linuxBeforeInstall: RegularFileProperty = objects.fileProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.RELATIVE)
        val linuxBeforeRemove: RegularFileProperty = objects.fileProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val appxStoreLogo: RegularFileProperty = objects.fileProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val appxSquare44x44Logo: RegularFileProperty = objects.fileProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val appxSquare150x150Logo: RegularFileProperty = objects.fileProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val appxWide310x150Logo: RegularFileProperty = objects.fileProperty()

        /**
         * The distributions DSL object providing all platform-specific settings. Not an input as a
         * whole: [packagingSettings] and [packagingFiles] track the part of it this format's
         * package is built from, so a setting of another format or OS leaves the task up to date.
         */
        @get:Internal
        var distributions: JvmApplicationDistributions? = null

        /**
         * The DSL settings this format's package is built from: the electron-builder config
         * generated for [targetFormat] (credentials redacted), followed by the settings the task
         * action reads outside that config.
         */
        @get:Input
        internal val packagingSettings: String
            get() = packagingInputs().settings

        /** The files the electron-builder config of [packagingSettings] points at. */
        @get:InputFiles
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        internal val packagingFiles: ConfigurableFileCollection
            get() = objects.fileCollection().from(packagingInputs().files)

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val macEntitlementsFile: RegularFileProperty = objects.fileProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val macRuntimeEntitlementsFile: RegularFileProperty = objects.fileProperty()

        @get:Input
        @get:Optional
        internal val nonValidatedMacBundleID: Property<String> = objects.nullableProperty()

        /** Embedded when app links apply (see [MacAppLinks]); the JVM app image already carries it. */
        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val macProvisioningProfile: RegularFileProperty = objects.fileProperty()

        /** `nativeDistributions { appLinks(…) }`: the Universal Links hosts (see [MacAppLinks]). */
        @get:Input
        internal val macAppLinkHosts: ListProperty<String> =
            objects.listProperty(String::class.java).convention(emptyList())

        @get:Internal
        internal val macAppExtensions: ListProperty<MacAppExtension> =
            objects.listProperty(MacAppExtension::class.java).convention(emptyList())

        // Tracks the .appex payload + per-extension entitlements/profiles for up-to-date checks.
        @get:InputFiles
        @get:Optional
        @get:PathSensitive(PathSensitivity.RELATIVE)
        internal val macAppExtensionFiles: ConfigurableFileCollection = objects.fileCollection()

        @get:Input
        @get:Optional
        val macAppStore: Property<Boolean> = objects.nullableProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.RELATIVE)
        val macPkgPreInstall: RegularFileProperty = objects.fileProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.RELATIVE)
        val macPkgPostInstall: RegularFileProperty = objects.fileProperty()

        @get:Optional
        @get:Nested
        internal var nonValidatedMacSigningSettings: MacOSSigningSettings? = null

        private val macSigner: MacSigner? by lazy {
            val nonValidatedSettings = nonValidatedMacSigningSettings
            if (currentOS == OS.MacOS) {
                if (nonValidatedSettings?.sign?.get() == true) {
                    val validatedSettings =
                        nonValidatedSettings.validate(nonValidatedMacBundleID, project, macAppStore)
                    MacSignerImpl(validatedSettings, runExternalTool)
                } else {
                    NoCertificateSigner(runExternalTool)
                }
            } else {
                null
            }
        }

        /** Prepares a private copy of the app image and packages it into [destinationDir] with electron-builder. */
        @TaskAction
        fun run() {
            val dist =
                this.distributions
                    ?: throw GradleException("distributions must be set on AbstractElectronBuilderPackageTask")

            if (!targetFormat.isCompatibleWithCurrentOS) {
                logger.lifecycle(
                    "Skipping ${targetFormat.name} packaging: not compatible with current OS ($currentOS)",
                )
                return
            }
            if (shouldSkipForMissingTool()) return

            val originalAppDir = resolveAppImageDir()
            logger.info("Resolved app image directory: ${originalAppDir.absolutePath}")

            val outputDir = destinationDir.ioFile.apply { mkdirs() }
            // A manifest left by a previous run describes a previous artifact; electron-builder
            // rewrites its own, and generateUpdateYmlIfNeeded() only fills a missing one.
            UpdateYmlPublish.deleteManifests(outputDir)

            // Create a task-private copy of the app image so parallel tasks don't
            // interfere when modifying .cfg files or signing the bundle. On macOS the copy is
            // renamed to the resolved bundle name so every format ships the same .app.
            val workingAppDir =
                copyAppImage(originalAppDir, outputDir, resolveWorkingAppDirName(originalAppDir), logger)

            ensureResourcesDirForElectronBuilder(workingAppDir)
            bundleSilentUpdateArtifacts(workingAppDir, dist)
            bundlePolkitPolicies(workingAppDir, dist)
            bundleFlathubMetadata(workingAppDir)
            ensureLinuxExecutableAlias(workingAppDir)
            updateExecutableTypeInAppImage(workingAppDir, targetFormat, logger, packageVersion.orNull)
            val hotUpdateLayout = applyWindowsHotUpdateLayout(workingAppDir)
            signWindowsAppImage(workingAppDir, outputDir, dist)
            ensureMacAdHocSigning(workingAppDir, targetFormat)
            val appxManifest = stageAppXManifest(dist, workingAppDir, outputDir)

            val (node, npm) = resolveNodeJs()
            validateNodeVersion(node)

            val linuxIconOverride = prepareLinuxIconSet(outputDir)
            val windowsIconOverride = resolveWindowsIcon()
            val silentUpdate = isLinuxSilentUpdateEnabled(dist)
            val polkitActions = dist.linux.polkitActions.actions
            val linuxAfterInstallTemplate = prepareLinuxAfterInstallTemplate(outputDir, silentUpdate, polkitActions)
            val linuxAfterRemoveTemplate = prepareLinuxAfterRemoveTemplate(outputDir, silentUpdate, polkitActions)
            if (targetFormat == TargetFormat.AppX) {
                stageAppXAssets(outputDir = outputDir, windowsIconOverride = windowsIconOverride)
            }
            if (targetFormat == TargetFormat.Pkg) {
                stagePkgScripts(outputDir)
            }
            val configFile =
                generateConfig(
                    distributions = dist,
                    appDir = workingAppDir,
                    outputDir = outputDir,
                    linuxIconOverride = linuxIconOverride,
                    windowsIconOverride = windowsIconOverride,
                    linuxScripts = LinuxScriptTemplates(linuxAfterInstallTemplate, linuxAfterRemoveTemplate),
                    hotUpdateLayout = hotUpdateLayout,
                    appxManifest = appxManifest,
                )
            ensureProjectPackageMetadata(outputDir, dist)

            cleanupParasiticFiles(outputDir)

            val toolManager = ElectronBuilderToolManager(execOperations, logger)
            val extraConfigArgs =
                buildList {
                    if (targetFormat == TargetFormat.Snap && dist.publish.github.enabled) {
                        add("--config.snap.publish=github")
                    }
                }
            val ebEnvironment =
                resolveElectronBuilderEnvironment(
                    targetFormat = targetFormat,
                    currentOs = currentOS,
                    currentArchitecture = currentArch,
                    logger = logger,
                ) + isolatedCacheEnv(outputDir) + pkgInstallerSigningEnv()
            toolManager.invoke(
                ElectronBuilderInvocation(
                    configFile = configFile,
                    prepackagedDir = workingAppDir,
                    outputDir = outputDir,
                    targets = buildElectronBuilderTargets(),
                    extraConfigArgs = extraConfigArgs,
                    node = node,
                    npm = npm,
                    toolDir = File(outputDir, ELECTRON_BUILDER_TOOL_DIR_NAME),
                    environment = ebEnvironment,
                    publishFlag = resolvePublishFlag(),
                ),
            )

            if (targetFormat == TargetFormat.Pkg) {
                signPkgInstaller(outputDir)
                verifyDeveloperIdPkgSignature(outputDir)
            }

            // Must run before signLinuxPackage(): rebuilding the .deb archive to recompress its
            // payload would invalidate any embedded/detached signature produced downstream.
            recompressDebWithXz(outputDir, dist)

            signLinuxPackage(outputDir, dist)

            // Must run before cleanupBuildTemporaries(), which removes the isolated npm cache
            // where the app-builder binary used to regenerate the blockmap lives.
            postProcessDmg(outputDir, dist)

            cleanupParasiticFiles(outputDir)
            cleanupBuildTemporaries(outputDir)
            configFile.delete()
            exportPackagingMetadata(outputDir, dist)
            generateUpdateYmlIfNeeded(outputDir, dist)
            logger.lifecycle("nucleus builder package written to ${outputDir.canonicalPath}")
        }

        private fun generateUpdateYmlIfNeeded(
            outputDir: File,
            dist: JvmApplicationDistributions,
        ) {
            val extension = targetFormat.updateArtifactExtension ?: return
            val channel = resolveUpdateChannel(dist)
            val ymlFilename = targetFormat.updateYmlFilename(channel)
            val version = packageVersion.orNull ?: "0.0.0"
            UpdateYmlGenerator.generateIfMissing(outputDir, ymlFilename, version, logger, artifactExtension = extension)
        }

        private fun resolveUpdateChannel(dist: JvmApplicationDistributions): ReleaseChannel {
            val publish = dist.publish
            return when {
                publish.github.enabled -> publish.github.channel
                publish.generic.enabled -> publish.generic.channel
                else -> ReleaseChannel.Latest
            }
        }

        private fun resolvePublishFlag(): String {
            val publish = distributions?.publish
            val anyProviderEnabled =
                publish != null && (publish.github.enabled || publish.s3.enabled || publish.generic.enabled)
            // Priority: env var > Gradle property > DSL default (never when no provider enabled).
            val flag =
                UpdateYmlPublish.resolvePublishFlag(
                    anyProviderEnabled = anyProviderEnabled,
                    envValue = System.getenv(UpdateYmlPublish.PUBLISH_MODE_ENV),
                    propValue = publishMode.orNull,
                    dslValue = publish?.publishMode?.id ?: "never",
                )
            logger.info("Resolved electron-builder publish mode: $flag")
            return flag
        }

        /**
         * Resolves the `node` and `npm` electron-builder runs with: the explicitly configured
         * installation, else the one the plugin provisions itself, else whatever is on `PATH`.
         */
        private fun resolveNodeJs(): Pair<File, File> {
            customNodePath.orNull?.let { return detectOnPath(it) }
            if (!nodeAutoDownload.get()) return detectOnPath(customNodePath = null)

            val installation =
                runCatching {
                    NodeToolchainProvisioner.provision(
                        request =
                            NodeToolchainRequest(
                                version = nodeVersion.get(),
                                os = currentOS,
                                arch = currentArch,
                                installBaseDir = File(nodeInstallDir.get()),
                            ),
                        execOperations = execOperations,
                        logger = logger,
                    )
                }.getOrElse { failure ->
                    // An offline machine with a usable Node.js installed should still package.
                    logger.warn(
                        "Could not provision Node.js ($failure) — falling back to the one on PATH. " +
                            "Set nativeDistributions { nodejs { autoDownload = false } } to silence this.",
                    )
                    return detectOnPath(customNodePath = null)
                }
            return installation.node to installation.npm
        }

        private fun detectOnPath(customNodePath: String?): Pair<File, File> {
            val node =
                NodeJsDetector.detectNode(customNodePath, logger) ?: throw GradleException(
                    "node not found. Node.js 18+ is required for electron-builder packaging. " +
                        "Enable nativeDistributions { nodejs { autoDownload } } to let the plugin " +
                        "download one, install Node.js, or set the " +
                        "'${NucleusProperties.ELECTRON_BUILDER_NODE_PATH}' Gradle property.",
                )
            val npm =
                NodeJsDetector.detectNpm(customNodePath, logger) ?: throw GradleException(
                    "npm not found next to ${node.absolutePath}. It provisions the pinned " +
                        "electron-builder toolchain from the plugin's package-lock.json. Install " +
                        "Node.js 18+ (npm ships with it) or set the " +
                        "'${NucleusProperties.ELECTRON_BUILDER_NODE_PATH}' Gradle property.",
                )
            return node to npm
        }

        private fun validateNodeVersion(node: File) {
            val version = NodeJsDetector.getNodeVersion(node) ?: return
            if (!NodeJsDetector.isNodeVersionSupported(version)) {
                throw GradleException(
                    "Node.js $version is not supported. Version 18+ is required for electron-builder.",
                )
            }
            logger.info("Using Node.js: ${node.absolutePath} ($version)")
        }

        private class PackagingInputs(
            val settings: String,
            val files: Set<File>,
        )

        /**
         * Generates the config the task action would, without the files it stages at execution
         * time (icon sets, DMG background padding, NSIS include, Linux script templates): those
         * derive from inputs tracked on their own.
         */
        private fun packagingInputs(): PackagingInputs {
            val dist = distributions
            if (dist == null || !targetFormat.isCompatibleWithCurrentOS) return PackagingInputs("", emptySet())

            val generator = ElectronBuilderConfigGenerator(redactSecrets = true)
            val arch = Arch.entries.first { it.id == targetArch.get() }
            val settings =
                buildString {
                    append(
                        generator.generateConfig(
                            distributions = dist,
                            targetFormat = targetFormat,
                            appImageDir = appImageRoot.asFile.getOrElse(File("")),
                            targetArch = arch,
                            startupWMClass = startupWMClass.orNull,
                            executableName = resolveExecutableName(),
                            macBundleName = macBundleName.orNull,
                        ),
                    )
                    appendSettingsReadOutsideConfig(dist, generator, arch)
                }
            val files = generator.referencedFiles.toMutableSet()
            if (targetFormat == TargetFormat.AppX) files += WindowsWidgetsPackaging.files(dist.windows.widgets)
            if (currentOS == OS.Linux && targetFormat in LINUX_SIGNED_FORMATS) {
                dist.linux.signing.keyFile.orNull
                    ?.let { files += it.asFile }
            }
            return PackagingInputs(settings, files)
        }

        /** What the task action reads from [dist] besides the generated config. */
        private fun StringBuilder.appendSettingsReadOutsideConfig(
            dist: JvmApplicationDistributions,
            generator: ElectronBuilderConfigGenerator,
            arch: Arch,
        ) {
            appendLine("# read by the task action")
            // resolvePublishFlag(), ensureProjectPackageMetadata()
            appendLine("publishMode: ${dist.publish.publishMode.id}")
            appendLine("description: ${dist.description}")
            appendLine("vendor: ${dist.vendor}")
            when (currentOS) {
                OS.Linux -> {
                    if (targetFormat in LINUX_SIGNED_FORMATS) {
                        // signLinuxPackage(), bundleSilentUpdateArtifacts()
                        val signing = dist.linux.signing
                        appendLine("linuxSigning.enabled: ${signing.enabled.get()}")
                        appendLine("linuxSigning.keyId: ${signing.keyId.orNull}")
                        appendLine("linuxSigning.passphrase: ${signing.passphrase.isPresent}")
                        appendLine("linuxSigning.debMethod: ${signing.debMethod}")
                        appendLine("linuxSigning.silentUpdate: ${signing.silentUpdate.get()}")
                    }
                    // writePolicies(), prepareLinuxAfterInstallTemplate(), prepareLinuxAfterRemoveTemplate()
                    if (targetFormat in POLKIT_FORMATS) {
                        for (action in dist.linux.polkitActions.actions) {
                            appendLine("polkitAction: ${LinuxPolkitActions.policyXml(action)}")
                        }
                    }
                }
                OS.Windows -> {
                    // signWindowsAppImage(), generateNsisInclude()
                    appendLine("windowsSigning.signNativeLibraries: ${dist.windows.signing.signNativeLibraries}")
                    appendLine("appName: ${dist.appName}")
                    // stageAppXManifest()
                    if (targetFormat == TargetFormat.AppX) {
                        appendLine(WindowsWidgetsPackaging.describe(dist.windows.widgets))
                        appendLine("appLinks: ${dist.appLinkHosts}")
                    }
                }
                OS.MacOS -> {
                    // exportMacOSPackagingMetadata() writes the DMG layout and install location
                    // next to every macOS package, whatever its format.
                    appendLine("installationPath: ${dist.macOS.installationPath}")
                    // resignApp() → MacAppLinks
                    appendLine("appLinks: ${dist.appLinkHosts}")
                    if (targetFormat != TargetFormat.Dmg) {
                        generator.generateMacConfig(this, dist, TargetFormat.Dmg, arch)
                    }
                }
            }
        }

        @Suppress("LongParameterList") // the task's inputs, passed from its single action
        private fun generateConfig(
            distributions: JvmApplicationDistributions,
            appDir: File,
            outputDir: File,
            linuxIconOverride: File?,
            windowsIconOverride: File?,
            linuxScripts: LinuxScriptTemplates,
            hotUpdateLayout: Boolean,
            appxManifest: AppXManifestFiles?,
        ): File {
            val configGenerator = ElectronBuilderConfigGenerator()
            val resolvedArch = Arch.entries.first { it.id == targetArch.get() }

            val (dmgBackgroundOverride, dmgWindowOverride) = if (targetFormat == TargetFormat.Dmg) {
                val bgFile = distributions.macOS.dmg.background.orNull?.asFile
                if (bgFile != null) {
                    val processedBg = padDmgBackgroundForTitleBar(bgFile, outputDir.resolve("dmg-assets"), logger)
                    val windowOverride = readImageDimensions(processedBg)?.let { (w, h) ->
                        ElectronBuilderConfigGenerator.DmgWindowOverride(w, h + MACOS_DMG_TITLE_BAR_HEIGHT)
                    }
                    processedBg to windowOverride
                } else {
                    null to null
                }
            } else {
                null to null
            }

            val nsisInclude = generateNsisInclude(distributions, appDir, outputDir, hotUpdateLayout)

            val configContent =
                configGenerator.generateConfig(
                    distributions = distributions,
                    targetFormat = targetFormat,
                    appImageDir = appDir,
                    targetArch = resolvedArch,
                    startupWMClass = startupWMClass.orNull,
                    linuxIconOverride = linuxIconOverride,
                    windowsIconOverride = windowsIconOverride,
                    linuxAfterInstallTemplate = linuxScripts.afterInstall,
                    linuxAfterRemoveTemplate = linuxScripts.afterRemove,
                    executableName = resolveExecutableName(),
                    dmgBackgroundOverride = dmgBackgroundOverride,
                    dmgWindowOverride = dmgWindowOverride,
                    nsisInclude = nsisInclude,
                    msiProjectHook = generateMsiProjectHook(appDir, outputDir),
                    macBundleName = macBundleName.orNull,
                    appxManifest = appxManifest,
                )
            val configFile = File(outputDir, "electron-builder.yml")
            configFile.writeText(configContent)
            logger.info("Generated electron-builder config at: ${configFile.absolutePath}")
            return configFile
        }

        /**
         * Lays the Windows app image out for hot updates (`versions\<version>\`, see
         * [WindowsHotUpdateLayout]) when the target is an NSIS installer.
         * Returns whether the layout was applied, which is what the NSIS include keys its hot
         * update support on.
         */
        private fun applyWindowsHotUpdateLayout(appDir: File): Boolean {
            if (currentOS != OS.Windows || targetFormat !in NSIS_FORMATS) return false
            val version = packageVersion.orNull?.takeIf { it.isNotBlank() } ?: DEFAULT_PACKAGE_VERSION
            val applied = WindowsHotUpdateLayout.apply(appDir, version)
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

        /**
         * Signs the app image's launchers (and, with `signNativeLibraries`, its DLLs) before
         * electron-builder packages it: `--prepackaged` skips electron-builder's own app signing,
         * which only covers the installer it produces. Runs after the hot update layout, which
         * moves the binaries but does not touch their bytes.
         */
        private fun signWindowsAppImage(
            appDir: File,
            outputDir: File,
            distributions: JvmApplicationDistributions,
        ) {
            val signing = distributions.windows.signing
            if (currentOS != OS.Windows || !signing.enabled) return
            WindowsAppImageSigner(
                settings = signing,
                description = distributions.appName ?: distributions.packageName ?: packageName.get(),
                architecture = currentArch,
                workDir = File(outputDir, ".nucleus-signing"),
                runTool = runExternalTool,
                logger = logger,
            ).sign(appDir)
        }

        /**
         * Generates the NSIS include script passed to electron-builder, or null when nothing needs
         * one. It chains, in order: the user's `nsis.includeScript`, the URL protocol registration and
         * app data removal (only without a user script, see [nucleusNsisMacros]) and the hot update hooks
         * ([WindowsHotUpdateNsis]) when [hotUpdateLayout] applies.
         */
        private fun generateNsisInclude(
            distributions: JvmApplicationDistributions,
            appDir: File,
            outputDir: File,
            hotUpdateLayout: Boolean,
        ): File? {
            if (currentOS != OS.Windows || targetFormat !in NSIS_FORMATS) return null
            val userInclude =
                distributions.windows.nsis.includeScript.orNull
                    ?.asFile
            val aotJarDir = aotJarDirOrNull(appDir)
            val nucleusMacros =
                nucleusNsisMacros(distributions, hasUserInclude = userInclude != null, pinAotJars = aotJarDir != null)
            // A user script may insert the pinning macro, so it is defined whenever there is one.
            if (nucleusMacros == null && !hotUpdateLayout && aotJarDir == null && userInclude == null) return null

            val script =
                buildString {
                    if (userInclude != null) {
                        if (hotUpdateLayout) WindowsHotUpdateNsis.warnOnConflicts(userInclude, logger)
                        if (aotJarDir != null) warnIfCustomInstallSkipsAotPinning(userInclude)
                        appendLine("!include \"${userInclude.absolutePath}\"")
                        appendLine()
                    }
                    appendLine(aotJarDir?.let { AotJarTimestamps.nsisMacros(it) } ?: AotJarTimestamps.NSIS_NO_OP_MACRO)
                    nucleusMacros?.let { appendLine(it) }
                    if (hotUpdateLayout) append(WindowsHotUpdateNsis.MACROS)
                    if (aotJarDir != null) {
                        // Neither the user's script nor the Nucleus macros declared customInstall.
                        appendLine("!ifmacrondef customInstall")
                        appendLine("  !macro customInstall")
                        appendLine("    !insertmacro ${AotJarTimestamps.NSIS_MACRO}")
                        appendLine("  !macroend")
                        appendLine("!endif")
                    }
                }

            val nshFile = File(outputDir, "nucleus-installer.nsh")
            nshFile.parentFile.mkdirs()
            // Write with a UTF-8 BOM so makensis detects the encoding and keeps non-ASCII
            // protocol names (e.g. Hebrew) intact. NSIS treats '#' as a comment, so a
            // "#pragma" directive would be inert — the BOM is the supported mechanism.
            nshFile.writeText("﻿$script", Charsets.UTF_8)
            logger.info("Generated NSIS include script at ${nshFile.absolutePath}")
            return nshFile
        }

        /** Generates the hook pinning the JARs' timestamps in the MSI, or null without an AOT cache. */
        private fun generateMsiProjectHook(
            appDir: File,
            outputDir: File,
        ): File? {
            if (currentOS != OS.Windows || targetFormat != TargetFormat.Msi) return null
            val aotJarDir = aotJarDirOrNull(appDir) ?: return null
            return File(outputDir, "nucleus-msi-project.cjs").apply {
                parentFile.mkdirs()
                writeText(AotJarTimestamps.msiProjectHook(aotJarDir))
            }
        }

        /**
         * The directory holding the image's AOT cache and classpath JARs, relative to the install
         * directory with Windows separators, or null when the image has no AOT cache.
         */
        private fun aotJarDirOrNull(appDir: File): String? =
            appDir
                .walk()
                .firstOrNull { it.isFile && it.name == AOT_CACHE_FILENAME }
                ?.parentFile
                ?.relativeTo(appDir)
                ?.path
                ?.replace('/', '\\')

        /**
         * A user `customInstall` replaces the one pinning the JARs' timestamps, so the installed app
         * would lose its AOT cache unless the script inserts the macro itself.
         */
        private fun warnIfCustomInstallSkipsAotPinning(userInclude: File) {
            val text = userInclude.readText()
            // `\b` keeps electron-builder's customInstallMode macro from matching.
            if (CUSTOM_INSTALL_MACRO.containsMatchIn(text) && AotJarTimestamps.NSIS_MACRO !in text) {
                logger.warn(
                    "nsis.includeScript declares customInstall: add `!insertmacro ${AotJarTimestamps.NSIS_MACRO}` " +
                        "to it, or the installed app's AOT cache is refused (the installer resets the JARs' " +
                        "modification times). The macro is always defined, empty without an AOT cache.",
                )
            }
        }

        /**
         * Builds the NSIS macros that register the declared URL protocol handlers (deep linking)
         * in the Windows registry at install time.
         *
         * electron-builder's `protocols` field only registers schemes on macOS (Info.plist) and
         * Linux (.desktop `x-scheme-handler`); the NSIS target ignores it. Windows therefore needs
         * explicit registry writes, which we emit via the `customInstall`/`customUnInstall` hooks.
         *
         * With `deleteAppDataOnUninstall`, the same `customUnInstall` also removes
         * `%APPDATA%\<runtimeAppId>` (see [appendAppDataRemoval]). Both live in one macro because
         * NSIS allows a single `customUnInstall`.
         *
         * Returns the macros, or null when there is nothing to emit or the user already supplied a
         * custom NSIS include script (whose own macros must not be overridden).
         */
        private fun nucleusNsisMacros(
            distributions: JvmApplicationDistributions,
            hasUserInclude: Boolean,
            pinAotJars: Boolean,
        ): String? {
            val appDataDir =
                runtimeAppId.orNull
                    ?.takeIf { distributions.windows.nsis.deleteAppDataOnUninstall }
                    ?.let { appDataDirNameOrNull(it) }
            if (distributions.protocols.isEmpty() && appDataDir == null) return null

            if (hasUserInclude) {
                if (distributions.protocols.isNotEmpty()) {
                    logger.warn(
                        "URL protocol handlers are declared but a custom nsis.includeScript is set; " +
                            "skipping automatic protocol registration. Register the schemes yourself " +
                            "in a customInstall macro inside your include script.",
                    )
                }
                if (appDataDir != null) {
                    logger.warn(
                        "deleteAppDataOnUninstall is set but a custom nsis.includeScript is set; " +
                            "%APPDATA%\\$appDataDir (NucleusApp.appId) is only removed if electron-builder " +
                            "derives the same name. Remove it yourself in a customUnInstall macro " +
                            "inside your include script.",
                    )
                }
                return null
            }

            // Pair each scheme with its human-readable protocol name. The (Default) value of
            // the protocol key is what Windows and Chrome show in the "Open with …?" prompt
            // (convention: "URL:<friendly name>"). Using the protocol name — which may be in
            // Hebrew/Arabic/etc. — instead of the raw scheme makes that prompt readable.
            // Falls back to appName, then to the scheme itself.
            val handlers =
                distributions.protocols
                    .flatMap { protocol ->
                        val friendlyName =
                            protocol.name.takeIf { it.isNotBlank() }
                                ?: distributions.appName
                        protocol.schemes
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .map { scheme -> scheme to (friendlyName ?: scheme) }
                    }.distinctBy { it.first }
            if (handlers.isEmpty() && appDataDir == null) return null

            // SHELL_CONTEXT resolves to HKLM (per-machine) or HKCU (per-user) automatically.
            // ${APP_EXECUTABLE_FILENAME} is provided by electron-builder's NSIS template.
            val script =
                buildString {
                    if (handlers.isNotEmpty()) {
                        appendLine("!macro customInstall")
                        if (pinAotJars) appendLine("  !insertmacro ${AotJarTimestamps.NSIS_MACRO}")
                        for ((scheme, friendlyName) in handlers) {
                            val key = "Software\\Classes\\$scheme"
                            appendLine("  DetailPrint \"Registering $scheme:// URL handler\"")
                            appendLine("  DeleteRegKey SHELL_CONTEXT \"$key\"")
                            appendLine("  WriteRegStr SHELL_CONTEXT \"$key\" \"\" \"URL:$friendlyName\"")
                            appendLine("  WriteRegStr SHELL_CONTEXT \"$key\" \"URL Protocol\" \"\"")
                            appendLine(
                                "  WriteRegStr SHELL_CONTEXT \"$key\\DefaultIcon\" \"\" " +
                                    "\"\$INSTDIR\\\${APP_EXECUTABLE_FILENAME},0\"",
                            )
                            appendLine(
                                "  WriteRegStr SHELL_CONTEXT \"$key\\shell\\open\\command\" \"\" " +
                                    "'\"\$INSTDIR\\\${APP_EXECUTABLE_FILENAME}\" \"%1\"'",
                            )
                        }
                        appendLine("!macroend")
                        appendLine()
                    }
                    appendLine("!macro customUnInstall")
                    if (handlers.isNotEmpty()) {
                        // Guard against auto-update: the new installer runs before the old uninstaller,
                        // so unconditional cleanup would drop a just-registered scheme.
                        appendLine("  \${ifNot} \${isUpdated}")
                        for ((scheme, _) in handlers) {
                            appendLine("    DeleteRegKey SHELL_CONTEXT \"Software\\Classes\\$scheme\"")
                        }
                        appendLine("  \${endIf}")
                    }
                    if (appDataDir != null) appendAppDataRemoval(appDataDir)
                    appendLine("!macroend")
                }

            logger.info(
                "NSIS macros: schemes ${handlers.joinToString { it.first }}; app data ${appDataDir.orEmpty()}",
            )
            return script
        }

        private fun exportPackagingMetadata(
            outputDir: File,
            distributions: JvmApplicationDistributions,
        ) {
            when (currentOS) {
                OS.Windows -> exportWindowsSigningMetadata(outputDir, distributions)
                OS.MacOS -> exportMacOSPackagingMetadata(outputDir, distributions)
                else -> {}
            }
        }

        private fun exportWindowsSigningMetadata(
            outputDir: File,
            distributions: JvmApplicationDistributions,
        ) {
            val signing = distributions.windows.signing
            if (!signing.enabled) return

            val certFile =
                signing.certificateFile.orNull
                    ?.asFile
                    ?.absolutePath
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

        private fun exportMacOSPackagingMetadata(
            outputDir: File,
            distributions: JvmApplicationDistributions,
        ) {
            val mac = distributions.macOS
            val appId =
                mac.bundleID?.takeIf { it.isNotBlank() }
                    ?: distributions.packageName?.let { "com.app.$it" }
            val sign = mac.signing.sign.orNull == true
            val dmg = mac.dmg

            // Copy DMG asset files to a subdirectory so they travel with the metadata artifact.
            // The background image is padded using native sips to compensate for the macOS
            // title bar — see issue #26 and padDmgBackgroundForTitleBar().
            val assetsDir = File(outputDir, "dmg-assets")
            val dmgBackground =
                dmg.background.orNull?.asFile?.let { bgFile ->
                    val padded = padDmgBackgroundForTitleBar(bgFile, assetsDir, logger)
                    copyDmgAsset(padded, assetsDir, "background")
                }
            val dmgBadgeIcon = copyDmgAsset(dmg.badgeIcon.orNull?.asFile, assetsDir, "badge-icon")
            val dmgIcon = copyDmgAsset(dmg.icon.orNull?.asFile, assetsDir, "icon")

            val metadata =
                buildString {
                    appendLine("{")
                    // Mirrors the config generator: the bundle name wins so a DMG rebuilt from this
                    // metadata on another machine stages the same .app the ZIP already ships.
                    val resolvedProductName =
                        macBundleName.orNull?.takeIf { it.isNotBlank() }
                            ?: distributions.appName ?: distributions.packageName ?: executableName.orNull
                    appendLine("  \"productName\": ${jsonStr(resolvedProductName)},")
                    appendLine("  \"appId\": ${jsonStr(appId)},")
                    appendLine("  \"copyright\": ${jsonStr(distributions.copyright)},")
                    appendLine("  \"artifactName\": ${jsonStr(distributions.artifactName)},")
                    appendLine("  \"compression\": ${jsonStr(distributions.compressionLevel?.id)},")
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
                                entry.name?.let { add("\"name\": \"${it.escapeForJson()}\"") }
                                entry.path?.let { add("\"path\": \"${it.escapeForJson()}\"") }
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

        /**
         * Copies a DMG asset file into the assets directory, preserving its extension.
         * Returns the relative path (e.g. "dmg-assets/background.png") or null if no source file.
         */
        private fun copyDmgAsset(
            source: File?,
            assetsDir: File,
            baseName: String,
        ): String? {
            if (source == null || !source.isFile) return null
            assetsDir.mkdirs()
            val dest = File(assetsDir, "$baseName.${source.extension}")
            // Skip copy when source is already the destination (e.g. padDmgBackgroundForTitleBar
            // wrote directly into assetsDir). Kotlin's copyTo(overwrite=true) deletes the target
            // before copying, which destroys the source when they are the same file (issue #166).
            if (source.canonicalPath != dest.canonicalPath) {
                source.copyTo(dest, overwrite = true)
                logger.info("Copied DMG asset: ${source.absolutePath} → ${dest.absolutePath}")
            }
            return "dmg-assets/${dest.name}"
        }

        private fun jsonStr(value: String?): String = value?.let { "\"${it.escapeForJson()}\"" } ?: "null"

        private fun ensureResourcesDirForElectronBuilder(appDir: File) {
            if (currentOS == OS.MacOS) return
            val resourcesDir = appDir.resolve("resources")
            if (!resourcesDir.exists()) {
                resourcesDir.mkdirs()
            }
        }

        private fun ensureMacAdHocSigning(
            appDir: File,
            targetFormat: TargetFormat,
        ) {
            if (currentOS != OS.MacOS) return
            if (!appDir.isDirectory) return

            // For an App Store PKG, re-sign the .app with the store entitlements after .cfg
            // modification. The jpackage task signed the app, but updateExecutableTypeInAppImage()
            // modified .cfg files which invalidated the code signature. We must re-sign before
            // electron-builder packages it into the PKG. A Developer ID PKG takes the DMG path below.
            if (targetFormat == TargetFormat.Pkg && macAppStore.orNull == true) {
                resignAppForAppStorePkg(appDir)
                return
            }

            // When signing is configured, re-sign properly with Developer ID so the app
            // passes notarization (timestamp + hardened runtime). Without this, DMG/ZIP
            // formats would ship with an ad-hoc signature that Apple rejects.
            val signer = macSigner
            if (signer != null && signer.settings != null) {
                resignApp(appDir, "${targetFormat.name} format")
                return
            }

            // Fallback: ad-hoc signing for unsigned builds
            logger.info("Applying ad-hoc code signature to macOS app before electron-builder packaging")

            execOperations.exec { spec ->
                spec.executable = "codesign"
                spec.args =
                    listOf(
                        "--force",
                        "--deep",
                        "--sign",
                        "-",
                        appDir.absolutePath,
                    )
                spec.isIgnoreExitValue = false
            }

            // The blanket `--deep` above re-signs embedded extensions ad-hoc, dropping their
            // own entitlements. When extensions are configured, re-sign them with their
            // entitlements and re-seal the outer bundle (without --deep) to preserve them.
            // NoCertificateSigner only signs on Apple Silicon; on Intel the --deep result stands.
            if (signer != null && currentArch == Arch.Arm64 && macAppExtensions.get().isNotEmpty()) {
                signAppExtensions(appDir, signer)
                signer.sign(appDir, macEntitlementsFile.orNull?.asFile, forceEntitlements = true)
            }

            logger.info("Ad-hoc signature applied successfully")
        }

        /**
         * Re-signs the .app bundle with the configured [macSigner], preserving Developer ID,
         * secure timestamp, and hardened runtime. This is needed because
         * [updateExecutableTypeInAppImage] modifies .cfg files which invalidates the
         * code signature applied earlier by jpackage.
         *
         * Mirrors the signing flow in [AbstractJPackageTask.modifyRuntimeOnMacOsIfNeeded]:
         * sign individual binaries inside-out, then seal each container directory.
         */
        private fun resignApp(
            appDir: File,
            label: String,
        ): File? {
            val signer = macSigner ?: return macEntitlementsFile.orNull?.asFile
            val appEntitlements = macEntitlementsFile.orNull?.asFile
            val runtimeEntitlements = macRuntimeEntitlementsFile.orNull?.asFile

            logger.info("Re-signing macOS app after .cfg modification for $label")

            // Re-sign all executables and dylibs in the runtime directory
            val runtimeDir = appDir.resolve("Contents/runtime")
            if (runtimeDir.exists()) {
                runtimeDir.walk().forEach { file ->
                    val path = file.toPath()
                    if (path.isRegularFile(LinkOption.NOFOLLOW_LINKS) &&
                        (path.isExecutable() || file.name.isDylibPath)
                    ) {
                        signer.sign(file, runtimeEntitlements)
                    }
                }
                signer.sign(runtimeDir, runtimeEntitlements, forceEntitlements = true)
            }

            // Re-sign native libs in Frameworks directory
            val frameworksDir = appDir.resolve("Contents/Frameworks")
            if (frameworksDir.exists()) {
                frameworksDir.walk().forEach { file ->
                    val path = file.toPath()
                    if (path.isRegularFile(LinkOption.NOFOLLOW_LINKS) && file.name.isDylibPath) {
                        signer.sign(file, appEntitlements)
                    }
                }
            }

            // Re-sign native libs shipped next to the launcher. GraalVM native image puts its
            // dylibs in Contents/MacOS/ and Contents/MacOS/lib/, and without signing them here they
            // keep the earlier ad-hoc signature and get rejected during notarization. The JVM
            // layout only has the launcher in Contents/MacOS/, so this is effectively a no-op there.
            val macOsDir = appDir.resolve("Contents/MacOS")
            if (macOsDir.exists()) {
                // The main binary is signed by the bundle signing below, so skip it here.
                val mainBinary = executableName.orNull?.let { macOsDir.resolve(it) }
                macOsDir.walk().forEach { file ->
                    if (file == mainBinary) return@forEach
                    val path = file.toPath()
                    if (path.isRegularFile(LinkOption.NOFOLLOW_LINKS) &&
                        (path.isExecutable() || file.name.isDylibPath)
                    ) {
                        signer.sign(file, appEntitlements)
                    }
                }
            }

            // Re-sign embedded app extensions (Contents/PlugIns) with their own entitlements
            // before sealing the outer bundle. The jpackage task embedded them; the copy that
            // electron-builder packages must carry a valid nested signature.
            signAppExtensions(appDir, signer)

            // Re-sign the entire app bundle, with the associated domains when app links apply.
            val bundleEntitlements =
                MacAppLinks.bundleEntitlements(
                    declaredHosts = macAppLinkHosts.get(),
                    appDir = appDir,
                    entitlements = appEntitlements,
                    provisioningProfile = macProvisioningProfile.orNull?.asFile,
                    signed = signer.settings != null,
                    runTool = runExternalTool,
                    logger = logger,
                    workDir = temporaryDir,
                )
            signer.sign(appDir, bundleEntitlements, forceEntitlements = true)
            return bundleEntitlements
        }

        /**
         * Re-signs each configured app extension found under `Contents/PlugIns/` with its own
         * entitlements, inside-out. Mirrors the embedding done by the jpackage task; here the
         * `.appex` already exists in the bundle copy and only needs a fresh signature.
         */
        private fun signAppExtensions(
            appDir: File,
            signer: MacSigner,
        ) {
            val extensions = macAppExtensions.get()
            if (extensions.isEmpty()) return

            val plugInsDir = appDir.resolve("Contents/PlugIns")
            for (extension in extensions) {
                val appex = extension.appex?.name?.let(plugInsDir::resolve)
                if (appex != null && appex.exists()) {
                    signBundleInsideOut(appex, extension.entitlements, signer)
                }
            }
        }

        /**
         * Signs a nested bundle (e.g. an `.appex`) inside-out: nested executables/dylibs in its
         * `Contents/Frameworks` first, then the bundle itself with its [entitlements].
         */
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

        /**
         * Re-signs the .app bundle for an App Store PKG. Delegates to [resignApp] for the core
         * signing, then re-signs the bundle with entitlements augmented with application-identifier
         * and team-identifier (required by TestFlight / Transporter, error 90886).
         */
        private fun resignAppForAppStorePkg(appDir: File) {
            val appEntitlements = resignApp(appDir, "App Store PKG format")

            val signer = macSigner ?: return
            // augmentEntitlementsForAppStore returns null when settings is null (NoCertificateSigner /
            // unsigned builds). Fall back to the original entitlements so the app is never re-signed
            // without them — which would silently strip sandbox entitlements from the bundle.
            val bundleEntitlements = augmentEntitlementsForAppStore(appEntitlements, signer.settings)
            signer.sign(appDir, bundleEntitlements ?: appEntitlements, forceEntitlements = true)
        }

        /**
         * Returns a copy of [entitlements] with `com.apple.application-identifier` and
         * `com.apple.developer.team-identifier` injected, which Apple requires for
         * TestFlight / App Store submissions.
         */
        private fun augmentEntitlementsForAppStore(
            entitlements: File?,
            settings: ValidatedMacOSSigningSettings?,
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
            val bundleId = settings.bundleID
            val appIdentifier = "$teamId.$bundleId"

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

        /**
         * Signs an App Store PKG installer with `productsign`.
         *
         * electron-builder's PKG target only knows the "Developer ID Installer" certificate type, so
         * for the store channel the config hands it no identity, it produces an unsigned PKG, and
         * this method re-signs it with the "3rd Party Mac Developer Installer" certificate. A
         * Developer ID PKG is signed by electron-builder itself and skips this step.
         */
        private fun signPkgInstaller(outputDir: File) {
            if (currentOS != OS.MacOS) return
            if (macAppStore.orNull != true) return

            val signer = macSigner ?: return
            val settings = signer.settings ?: return

            // Resolve the installer identity from the configured Application identity
            val installerIdentity = "3rd Party Mac Developer Installer: ${settings.bareIdentityName}"

            val pkgFile =
                outputDir
                    .listFiles()
                    ?.firstOrNull { it.isFile && it.extension == "pkg" }
                    ?: run {
                        logger.warn("No .pkg file found in output directory; skipping PKG signing")
                        return
                    }

            logger.info("Signing PKG installer for App Store: ${pkgFile.name}")
            logger.info("Using installer identity: $installerIdentity")

            val signedPkg = File(outputDir, "${pkgFile.nameWithoutExtension}-signed.pkg")
            val keychainPath = settings.keychain?.absolutePath

            execOperations.exec { spec ->
                spec.executable = "productsign"
                spec.args =
                    buildList {
                        add("--sign")
                        add(installerIdentity)
                        if (keychainPath != null) {
                            add("--keychain")
                            add(keychainPath)
                        }
                        add(pkgFile.absolutePath)
                        add(signedPkg.absolutePath)
                    }
                spec.isIgnoreExitValue = false
            }

            // Replace the unsigned PKG with the signed one
            pkgFile.delete()
            signedPkg.renameTo(pkgFile)
            logger.lifecycle("Signed PKG installer: ${pkgFile.name}")
        }

        /**
         * Stages `macOS { pkg { preInstall / postInstall } }` under electron-builder's build
         * resources directory (`<outputDir>/build`, the same root as the AppX assets), see
         * [MacPkgScripts].
         */
        private fun stagePkgScripts(outputDir: File) {
            val staged =
                MacPkgScripts.stage(
                    buildResourcesDir = outputDir.resolve("build"),
                    preInstall = macPkgPreInstall.orNull?.asFile,
                    postInstall = macPkgPostInstall.orNull?.asFile,
                    appStore = macAppStore.orNull == true,
                )
            if (staged != null) {
                logger.info("Staged PKG install scripts: ${staged.listFiles()?.map { it.name }}")
            }
        }

        /**
         * electron-builder signs a Developer ID PKG itself (`productbuild --sign`) and looks the
         * "Developer ID Installer" certificate up in the keychain named by `CSC_KEYCHAIN`, so a
         * keychain configured in the signing DSL must be handed over; without it only the default
         * keychain search list is consulted.
         */
        private fun pkgInstallerSigningEnv(): Map<String, String> {
            if (currentOS != OS.MacOS || targetFormat != TargetFormat.Pkg || macAppStore.orNull == true) {
                return emptyMap()
            }
            val keychain = macSigner?.settings?.keychain ?: return emptyMap()
            return mapOf("CSC_KEYCHAIN" to keychain.absolutePath)
        }

        /**
         * electron-builder silently emits an unsigned PKG when it finds no "Developer ID Installer"
         * certificate matching the configured identity. When signing is configured for a Developer
         * ID PKG, fail loudly instead of shipping an installer Gatekeeper will refuse.
         */
        private fun verifyDeveloperIdPkgSignature(outputDir: File) {
            if (currentOS != OS.MacOS || macAppStore.orNull == true) return
            val settings = macSigner?.settings ?: return
            val pkgFile =
                outputDir
                    .listFiles()
                    ?.firstOrNull { it.isFile && it.extension == "pkg" }
                    ?: return

            var output = ""
            val result =
                runExternalTool(
                    tool = File("/usr/sbin/pkgutil"),
                    args = listOf("--check-signature", pkgFile.absolutePath),
                    checkExitCodeIsNormal = false,
                    processStdout = { output = it },
                )
            if (output.contains("no signature")) {
                val keychainHint = settings.keychain?.let { " in keychain ${it.absolutePath}" }.orEmpty()
                throw GradleException(
                    "${pkgFile.name} is not signed: electron-builder found no \"Developer ID Installer\" " +
                        "certificate matching '${settings.bareIdentityName}'$keychainHint. Import the " +
                        "Developer ID Installer certificate of the same team, or set " +
                        "macOS { pkg { appStore = true } } for the Mac App Store channel.\n$output",
                )
            }
            if (result.exitValue != 0) {
                // Signed, but the chain did not validate — an expired certificate or a keychain
                // missing the Apple intermediate. Report it as such instead of "no certificate".
                logger.warn(
                    "${pkgFile.name} carries a signature that pkgutil could not validate. " +
                        "Check the certificate chain (expiry, Apple WWDR intermediate).\n$output",
                )
                return
            }
            logger.lifecycle("Verified Developer ID signature of ${pkgFile.name}")
        }

        /**
         * Post-processes the DMG electron-builder just produced: recompresses it with LZMA (ULMO)
         * when [shouldRecompressDmg] allows it, signs it when `dmg.sign = true`, then refreshes the
         * auto-update blockmap/manifest checksums once for the final image.
         *
         * Nucleus signs the image itself (#828): electron-builder only finds a DMG identity through
         * `CSC_NAME` or keychain auto-discovery, both of which the plugin leaves off so it never
         * re-signs the `.app`, and then skips `dmg.sign` without a word. Signing here also honours
         * the configured keychain, adds a secure timestamp, and comes after recompression (which
         * drops any signature) and before the notarization task.
         *
         * Skipped when electron-builder is publishing inline, since the DMG has already been uploaded.
         */
        private fun postProcessDmg(
            outputDir: File,
            dist: JvmApplicationDistributions,
        ) {
            if (currentOS != OS.MacOS) return
            if (targetFormat != TargetFormat.Dmg) return

            val recompress = shouldRecompressDmg(dist)
            val signing = if (dist.macOS.dmg.sign) dmgSigningSettings() else null
            if (!recompress && signing == null) return

            if (resolvePublishFlag() != "never") {
                logger.warn(
                    "Skipping DMG post-processing (LZMA recompression, signing): electron-builder is " +
                        "publishing inline (publish != never), so the DMG has already been uploaded. Use a " +
                        "separate upload step (publish = never) to get a recompressed, signed DMG.",
                )
                return
            }

            val dmgFiles =
                outputDir
                    .listFiles { f -> f.isFile && f.extension.equals("dmg", ignoreCase = true) }
                    ?.toList()
                    .orEmpty()
            if (dmgFiles.isEmpty()) {
                logger.info("No .dmg artifact found to post-process in ${outputDir.absolutePath}")
                return
            }

            val resolvedArch = Arch.entries.first { it.id == targetArch.get() }
            val appBuilder = MacDmgLzma.locateAppBuilder(outputDir, resolvedArch)
            if (appBuilder == null) {
                logger.info("app-builder not found in npm cache; blockmaps will be dropped after post-processing")
            }
            for (dmg in dmgFiles) {
                if (recompress) recompressSingleDmg(dmg)
                signing?.let { signDmg(dmg, it) }
                refreshDmgMetadata(dmg, appBuilder)
                verifyDmg(dmg)
            }
        }

        /**
         * Whether to recompress the DMG with LZMA (ULMO): electron-builder's bundled dmgbuild caps DMG
         * compression at bzip2 (UDBZ), while `hdiutil convert -format ULMO` is ~20% smaller.
         *
         * Only when the user opted into [CompressionLevel.Ultra], left the DMG format unpinned, and
         * targets macOS 10.15+ (ULMO images do not mount on older systems).
         */
        private fun shouldRecompressDmg(dist: JvmApplicationDistributions): Boolean {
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

        /** The identity `dmg.sign = true` signs with, or null (with a warning) when macOS signing is off. */
        private fun dmgSigningSettings(): ValidatedMacOSSigningSettings? {
            val settings = macSigner?.settings
            if (settings == null) {
                logger.warn(
                    "dmg.sign = true but no signing identity is configured " +
                        "(macOS { signing { sign = true; identity = \"…\" } }): the DMG is left unsigned.",
                )
            }
            return settings
        }

        private fun recompressSingleDmg(dmg: File) {
            val sizeBefore = dmg.length()

            val recompressed = File(dmg.parentFile, "${dmg.nameWithoutExtension}.ulmo.dmg")
            if (recompressed.exists()) recompressed.delete()

            logger.lifecycle("Recompressing ${dmg.name} with LZMA (ULMO)…")
            execOperations.exec { spec ->
                spec.executable = "hdiutil"
                spec.args =
                    listOf("convert", dmg.absolutePath, "-format", "ULMO", "-o", recompressed.absolutePath, "-quiet")
                spec.isIgnoreExitValue = false
            }
            if (!recompressed.isFile) {
                throw GradleException("LZMA recompression produced no output: ${recompressed.absolutePath}")
            }

            if (!dmg.delete()) throw GradleException("Could not replace original DMG: ${dmg.absolutePath}")
            if (!recompressed.renameTo(dmg)) {
                recompressed.copyTo(dmg, overwrite = true)
                recompressed.delete()
            }

            val sizeAfter = dmg.length()
            val savedPct = if (sizeBefore > 0) (sizeBefore - sizeAfter) * PERCENT / sizeBefore else 0.0
            logger.lifecycle(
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

        /**
         * Signs [dmg] with the configured Developer ID Application identity. Uses `--force` directly
         * (no prior `--remove-signature`, which fails on an unsigned image).
         */
        private fun signDmg(
            dmg: File,
            settings: ValidatedMacOSSigningSettings,
        ) {
            logger.lifecycle("Signing ${dmg.name} with '${settings.fullDeveloperID}'")
            execOperations.exec { spec ->
                spec.executable = "codesign"
                spec.args =
                    buildList {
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
                spec.isIgnoreExitValue = false
            }
        }

        /**
         * Regenerates the differential-update blockmap for the post-processed [dmg] (via electron-builder's
         * app-builder) and rewrites the sha512/size/blockMapSize any local manifest records for it.
         * When app-builder is unavailable, the stale blockmap is dropped and updaters fall back to a
         * full download.
         */
        private fun refreshDmgMetadata(
            dmg: File,
            appBuilder: File?,
        ) {
            val blockmap = File(dmg.parentFile, "${dmg.name}.blockmap")
            var newBlockMapSize: Long? = null
            if (appBuilder != null) {
                // Best effort: whatever app-builder fails with, the stale blockmap is dropped instead.
                @Suppress("TooGenericExceptionCaught")
                try {
                    execOperations.exec { spec ->
                        spec.executable = appBuilder.absolutePath
                        spec.args = listOf("blockmap", "--input", dmg.absolutePath, "--output", blockmap.absolutePath)
                        spec.isIgnoreExitValue = false
                    }
                    if (blockmap.isFile) newBlockMapSize = blockmap.length()
                } catch (e: Exception) {
                    logger.warn("Failed to regenerate blockmap for ${dmg.name}: ${e.message}. Dropping stale blockmap.")
                    blockmap.delete()
                }
            } else if (blockmap.exists()) {
                blockmap.delete()
            }

            val newHash = UpdateYmlChecksums.sha512Base64(dmg)
            val newSize = dmg.length()
            val ymls =
                dmg.parentFile.listFiles { f ->
                    f.isFile && (f.extension == "yml" || f.extension == "yaml")
                } ?: return
            for (yml in ymls) {
                val content = yml.readText()
                if (!content.contains(dmg.name)) continue
                val updated = UpdateYmlChecksums.updateYamlEntry(content, dmg.name, newHash, newSize, newBlockMapSize)
                if (updated != content) {
                    yml.writeText(updated)
                    logger.lifecycle("Updated auto-update manifest ${yml.name} for ${dmg.name}")
                }
            }
        }

        /** Verifies the post-processed image mounts and its checksums are intact. */
        private fun verifyDmg(dmg: File) {
            execOperations.exec { spec ->
                spec.executable = "hdiutil"
                spec.args = listOf("verify", dmg.absolutePath)
                spec.isIgnoreExitValue = false
            }
        }

        /**
         * Post-processes the `.deb` electron-builder just produced by recompressing its `data.tar`
         * payload at maximum xz effort (`dpkg-deb --build -Zxz -z9 -Sextreme`, i.e. `xz -9e`).
         *
         * electron-builder builds debs via fpm, whose `compression: maximum` does not raise the
         * internal xz level — the payload stays at fpm's default preset. Re-building the deb with
         * `dpkg-deb` at the highest xz effort typically shrinks it ~25%. Mirrors [recompressDmgWithLzma].
         *
         * Runs only when the user opted into [CompressionLevel.Ultra] and electron-builder is not
         * publishing inline (mirroring the DMG path). RPM payload recompression would require
         * rebuilding via rpmbuild/rpmrebuild and is out of scope.
         */
        private fun recompressDebWithXz(
            outputDir: File,
            dist: JvmApplicationDistributions,
        ) {
            if (currentOS != OS.Linux) return
            if (targetFormat != TargetFormat.Deb) return
            if (dist.compressionLevel != CompressionLevel.Ultra) return
            if (resolvePublishFlag() != "never") {
                logger.warn(
                    "Skipping xz deb recompression: electron-builder is publishing inline " +
                        "(publish != never), so the .deb has already been uploaded. Use a separate " +
                        "upload step (publish = never) to benefit from recompression.",
                )
                return
            }

            val dpkgDeb = findExecutableInPath("dpkg-deb")
            if (dpkgDeb == null) {
                logger.info("dpkg-deb not found in PATH; skipping xz deb recompression")
                return
            }

            val debs =
                outputDir
                    .listFiles { f -> f.isFile && f.extension.equals("deb", ignoreCase = true) }
                    ?.toList()
                    .orEmpty()
            if (debs.isEmpty()) {
                logger.info("No .deb artifact found to recompress in ${outputDir.absolutePath}")
                return
            }
            for (deb in debs) {
                recompressSingleDeb(deb, dpkgDeb)
            }
        }

        private fun recompressSingleDeb(
            deb: File,
            dpkgDeb: File,
        ) {
            val sizeBefore = deb.length()
            val extractDir = File(deb.parentFile, "${deb.nameWithoutExtension}.xz-repack")
            val rebuilt = File(deb.parentFile, "${deb.nameWithoutExtension}.xz.deb")
            try {
                extractDir.deleteRecursively()
                if (rebuilt.exists()) rebuilt.delete()

                logger.lifecycle("Recompressing ${deb.name} with xz -9e…")
                // Raw-extract preserves the DEBIAN/ control files, permissions, symlinks and conffiles.
                execOperations.exec { spec ->
                    spec.executable = dpkgDeb.absolutePath
                    spec.args = listOf("--raw-extract", deb.absolutePath, extractDir.absolutePath)
                    spec.isIgnoreExitValue = false
                }
                execOperations.exec { spec ->
                    spec.executable = dpkgDeb.absolutePath
                    // --root-owner-group forces uid/gid 0:0; without it the rebuilt archive would
                    // record the build user's ownership instead of the root:root that fpm emits.
                    spec.args =
                        listOf(
                            "--root-owner-group",
                            "--build",
                            "-Zxz",
                            "-z9",
                            "-Sextreme",
                            extractDir.absolutePath,
                            rebuilt.absolutePath,
                        )
                    spec.isIgnoreExitValue = false
                }
                if (!rebuilt.isFile) {
                    throw GradleException("xz deb recompression produced no output: ${rebuilt.absolutePath}")
                }
                verifyDeb(dpkgDeb, rebuilt)

                if (rebuilt.length() >= sizeBefore) {
                    logger.lifecycle(
                        "Recompressed ${deb.name} is not smaller " +
                            "(${rebuilt.length()} ≥ $sizeBefore bytes); keeping the original",
                    )
                    return
                }

                if (!deb.delete()) throw GradleException("Could not replace original deb: ${deb.absolutePath}")
                if (!rebuilt.renameTo(deb)) {
                    rebuilt.copyTo(deb, overwrite = true)
                    rebuilt.delete()
                }

                refreshDebMetadata(deb)

                val sizeAfter = deb.length()
                val savedPct = if (sizeBefore > 0) (sizeBefore - sizeAfter) * PERCENT / sizeBefore else 0.0
                logger.lifecycle(
                    String.format(
                        Locale.ROOT,
                        "xz recompression: %s  %,d → %,d bytes (−%.1f%%)",
                        deb.name,
                        sizeBefore,
                        sizeAfter,
                        savedPct,
                    ),
                )
            } finally {
                extractDir.deleteRecursively()
                if (rebuilt.exists()) rebuilt.delete()
            }
        }

        /** Verifies the rebuilt [deb] is a well-formed archive before it replaces the original. */
        private fun verifyDeb(
            dpkgDeb: File,
            deb: File,
        ) {
            execOperations.exec { spec ->
                spec.executable = dpkgDeb.absolutePath
                spec.args = listOf("--info", deb.absolutePath)
                spec.isIgnoreExitValue = false
                spec.standardOutput = ByteArrayOutputStream()
            }
            execOperations.exec { spec ->
                spec.executable = dpkgDeb.absolutePath
                spec.args = listOf("--contents", deb.absolutePath)
                spec.isIgnoreExitValue = false
                spec.standardOutput = ByteArrayOutputStream()
            }
        }

        /**
         * Refreshes auto-update metadata after a deb is recompressed: drops the now-stale blockmap
         * (updaters fall back to a full download) and rewrites the sha512/size of any manifest entry
         * that references [deb]. Mirrors [refreshDmgMetadata]; a no-op in the common publish = never
         * case where no manifest exists yet (it is generated afterwards from the recompressed file).
         */
        private fun refreshDebMetadata(deb: File) {
            val blockmap = File(deb.parentFile, "${deb.name}.blockmap")
            if (blockmap.exists()) blockmap.delete()

            val newHash = UpdateYmlChecksums.sha512Base64(deb)
            val newSize = deb.length()
            val ymls =
                deb.parentFile.listFiles { f ->
                    f.isFile && (f.extension == "yml" || f.extension == "yaml")
                } ?: return
            for (yml in ymls) {
                val content = yml.readText()
                if (!content.contains(deb.name)) continue
                val updated = UpdateYmlChecksums.updateYamlEntry(content, deb.name, newHash, newSize, null)
                if (updated != content) {
                    yml.writeText(updated)
                    logger.lifecycle("Updated auto-update manifest ${yml.name} for ${deb.name}")
                }
            }
        }

        private fun findExecutableInPath(executableName: String): File? {
            val pathEnv = System.getenv("PATH") ?: return null
            return pathEnv.split(File.pathSeparator).firstNotNullOfOrNull { dir ->
                File(dir, executableName).takeIf { it.isFile && it.canExecute() }
            }
        }

        /**
         * Signs the produced `.deb`/`.rpm` with a GPG key and exports the public key next to
         * each artifact, so users can verify a direct download (`gpg --verify` / `rpm -K`)
         * without configuring a repository. No-op unless Linux signing is enabled.
         */
        private fun signLinuxPackage(
            outputDir: File,
            dist: JvmApplicationDistributions,
        ) {
            if (currentOS != OS.Linux) return
            if (targetFormat != TargetFormat.Deb && targetFormat != TargetFormat.Rpm) return

            val signing = dist.linux.signing
            if (!signing.enabled.get()) return

            val keyId = signing.keyId.orNull
            if (keyId.isNullOrBlank()) {
                logger.warn("Linux signing enabled but no signing.keyId configured; skipping signing")
                return
            }

            val packages =
                outputDir
                    .listFiles { file ->
                        file.isFile && (file.extension.equals("deb", true) || file.extension.equals("rpm", true))
                    }?.toList()
                    .orEmpty()
            if (packages.isEmpty()) {
                logger.warn("Linux signing enabled but no .deb/.rpm artifacts found in ${outputDir.absolutePath}")
                return
            }

            LinuxSigner(runExternalTool, logger).sign(
                packages = packages,
                keyId = keyId,
                keyFile =
                    signing.keyFile.orNull
                        ?.asFile,
                passphrase = signing.passphrase.orNull,
                debMethod = signing.debMethod,
                requireDetachedSignature = isLinuxSilentUpdateEnabled(dist),
            )
        }

        /**
         * Whether passwordless signature-verified self-update should be wired into this DEB/RPM.
         * Requires Linux, a deb/rpm target, and signing to be fully configured.
         */
        private fun isLinuxSilentUpdateEnabled(dist: JvmApplicationDistributions): Boolean {
            if (currentOS != OS.Linux) return false
            if (targetFormat != TargetFormat.Deb && targetFormat != TargetFormat.Rpm) return false
            val signing = dist.linux.signing
            if (!signing.silentUpdate.get()) return false
            if (!signing.enabled.get()) {
                logger.warn("linux.signing.silentUpdate requires linux.signing.enabled = true; ignoring silentUpdate")
                return false
            }
            if (signing.keyId.orNull.isNullOrBlank()) {
                logger.warn("linux.signing.silentUpdate requires a signing.keyId; ignoring silentUpdate")
                return false
            }
            return true
        }

        /**
         * Ships silent-update artifacts in the **package payload** (helper + public key).
         * afterInstall only installs polkit — see [LinuxUpdateHelper.polkitAfterInstallFragment].
         */
        /** Ships the `linux.polkitActions` policies in the payload, see [LinuxPolkitActions]. */
        private fun bundlePolkitPolicies(
            workingAppDir: File,
            dist: JvmApplicationDistributions,
        ) {
            if (currentOS != OS.Linux || targetFormat !in POLKIT_FORMATS) return
            LinuxPolkitActions.writePolicies(workingAppDir, dist.linux.polkitActions.actions)
        }

        /** Writes [FlathubRepository.archiveFiles] into a Linux `Tar` archive when `flathub { }` is set. */
        private fun bundleFlathubMetadata(workingAppDir: File) {
            if (currentOS != OS.Linux || targetFormat != TargetFormat.Tar) return
            val spec = flathubSpec.orNull ?: return
            val icon =
                flathubIcon.orNull?.asFile
                    ?: throw GradleException(
                        "linux { flathub { } } needs an icon: flathub { iconFile } or linux.iconFile",
                    )
            val iconPng = icon.readBytes()
            val problems = FlathubChecks.problems(spec) + listOfNotNull(FlathubChecks.iconProblem(iconPng))
            if (problems.isNotEmpty()) {
                throw GradleException(
                    "linux { flathub { } } is not ready for Flathub:\n" + problems.joinToString("\n") { "  - $it" },
                )
            }
            FlathubRepository.archiveFiles(spec, iconPng).forEach { (path, content) ->
                workingAppDir.resolve(path).apply { parentFile.mkdirs() }.writeBytes(content)
            }
            logger.info("Bundled the Flathub metadata of ${spec.appId} ${spec.version} under share/")
        }

        private fun bundleSilentUpdateArtifacts(
            workingAppDir: File,
            dist: JvmApplicationDistributions,
        ) {
            if (!isLinuxSilentUpdateEnabled(dist)) return
            val signing = dist.linux.signing
            val keyId = signing.keyId.orNull ?: return

            val keyDest = workingAppDir.resolve(LinuxUpdateHelper.PUBLIC_KEY_RELATIVE_PATH)
            keyDest.parentFile.mkdirs()
            LinuxSigner(runExternalTool, logger).exportPublicKey(
                keyId = keyId,
                keyFile =
                    signing.keyFile.orNull
                        ?.asFile,
                passphrase = signing.passphrase.orNull,
                destination = keyDest,
            )
            LinuxUpdateHelper.writeHelper(workingAppDir)
            logger.lifecycle(
                "Bundled silent-update artifacts " +
                    "(${LinuxUpdateHelper.HELPER_FILE_NAME}, ${LinuxUpdateHelper.PUBLIC_KEY_RELATIVE_PATH})",
            )
        }

        private fun prepareLinuxIconSet(outputDir: File): File? {
            if (currentOS != OS.Linux) return null

            val iconFile = linuxIconFile.orNull?.asFile ?: return null
            if (!iconFile.isFile) {
                logger.warn("Linux icon file not found: ${iconFile.absolutePath}")
                return null
            }

            val extension = iconFile.extension.lowercase(Locale.ROOT)
            if (extension != "png") {
                // Let electron-builder handle non-PNG icons as-is.
                return iconFile
            }

            val source = ImageIO.read(iconFile)
            if (source == null) {
                logger.warn("Unable to read Linux icon: ${iconFile.absolutePath}")
                return iconFile
            }

            val iconsDir = outputDir.resolve("linux-icons")
            if (iconsDir.exists()) iconsDir.deleteRecursively()
            iconsDir.mkdirs()

            @Suppress("MagicNumber")
            val sizes = listOf(16, 32, 48, 64, 128, 256, 512)
            for (size in sizes) {
                val resized = resizeIcon(source, size, size)
                val target = iconsDir.resolve("${size}x$size.png")
                ImageIO.write(resized, "png", target)
            }
            logger.info("Generated Linux icon set at: ${iconsDir.absolutePath}")
            return iconsDir
        }

        private fun resolveWindowsIcon(): File? {
            if (currentOS != OS.Windows) return null

            val iconFile = windowsIconFile.orNull?.asFile ?: return null
            if (!iconFile.isFile) {
                logger.warn("Windows icon file not found: ${iconFile.absolutePath}")
                return null
            }
            return iconFile
        }

        /** Prepared Linux package maintainer script templates, `null` when the format has none. */
        private data class LinuxScriptTemplates(
            val afterInstall: File?,
            val afterRemove: File?,
        )

        /**
         * For an AppX: the `<Extensions>` the stock template cannot express, in one file ending with
         * the user's `customExtensions`. Widgets (`windows { widgets { } }`) also copy their images
         * into the app image and bring their own template (see [WindowsWidgetsPackaging]); app links
         * (`appLinks(…)`) add the `windows.appUriHandler` extension (see [AppXAppLinks]). `null` when
         * the app declares neither, so electron-builder reads the user's files directly.
         */
        private fun stageAppXManifest(
            dist: JvmApplicationDistributions,
            appDir: File,
            outputDir: File,
        ): AppXManifestFiles? {
            if (dist.appLinkHosts.isNotEmpty() && currentOS == OS.Windows && targetFormat != TargetFormat.AppX) {
                logger.warn(
                    "appLinks: ${targetFormat.name} has no package identity, so its https:// links keep opening " +
                        "in the browser. Only the AppX / MSIX package registers them.",
                )
            }
            if (targetFormat != TargetFormat.AppX) return null
            val widgets = dist.windows.widgets
            val hosts = AppLinkHosts.normalize(dist.appLinkHosts)
            if (widgets.definitions.isEmpty() && hosts.isEmpty()) return null

            val extraExtensions =
                (if (hosts.isEmpty()) "" else AppXAppLinks.extensionsXml(hosts)) +
                    dist.windows.appx.customExtensions.orNull
                        ?.asFile
                        ?.readText()
                        .orEmpty()
            if (widgets.definitions.isEmpty()) {
                val extensions = outputDir.resolve("appx-extensions.xml").apply { writeText(extraExtensions) }
                return AppXManifestFiles(template = null, extensions = extensions)
            }
            val staged =
                WindowsWidgetsPackaging.stage(
                    widgets = widgets,
                    identity = WindowsWidgetsPackaging.identity(dist),
                    displayName = WindowsWidgetsPackaging.displayName(dist),
                    executableName =
                        resolveExecutableName() ?: throw GradleException("No executable name for the widget provider"),
                    appImageDir = appDir,
                    workDir = outputDir.resolve("widgets"),
                    extraExtensions = extraExtensions,
                    warn = logger::warn,
                )
            return AppXManifestFiles(staged.manifestTemplate, staged.extensions)
        }

        /**
         * Stages the AppX logos in electron-builder's `build/appx`: each declared logo, or else the
         * app's icon, at every scale and target size Windows asks for (see [appXAssetFiles]).
         * A logo left out would be electron-builder's sample one, which the Store rejects.
         */
        private fun stageAppXAssets(
            outputDir: File,
            windowsIconOverride: File?,
        ) {
            val stagedAssetsDir = outputDir.resolve("build").resolve("appx")
            stagedAssetsDir.deleteRecursively()

            val sources =
                mapOf(
                    AppXLogo.StoreLogo to appxStoreLogo,
                    AppXLogo.Square44x44Logo to appxSquare44x44Logo,
                    AppXLogo.Square150x150Logo to appxSquare150x150Logo,
                    AppXLogo.Wide310x150Logo to appxWide310x150Logo,
                ).mapValues { (_, property) -> property.orNull?.asFile }
            for (source in sources.values.filterNotNull()) {
                if (!source.isFile) throw GradleException("AppX asset file not found: ${source.absolutePath}")
            }
            val fallbackImage by lazy {
                readIconImage(windowsIconOverride) ?: readIconImage(linuxIconFile.orNull?.asFile)
            }

            for ((logo, file) in sources) {
                val image =
                    if (file != null) {
                        readIconImage(file)
                            ?: throw GradleException("AppX asset is not a readable image: ${file.absolutePath}")
                    } else {
                        fallbackImage
                    }
                if (image == null) {
                    logger.warn(
                        "No AppX ${logo.baseName} and no readable app icon to make it from: the package gets " +
                            "electron-builder's sample logo, which the Microsoft Store rejects. Set " +
                            "windows { appx { ${logo.name.replaceFirstChar { it.lowercase() }}.set(...) } }.",
                    )
                    continue
                }
                val enlarged = writeAppXAssets(logo, image, stagedAssetsDir)
                if (enlarged.isNotEmpty()) {
                    logger.warn(
                        "AppX ${logo.baseName}: the ${image.width}x${image.height} source is enlarged for " +
                            "${enlarged.joinToString { it.fileName }}. Provide a larger image for a sharp logo " +
                            "at high display scaling.",
                    )
                }
            }
        }

        private fun shouldSkipForMissingTool(): Boolean {
            if (currentOS != OS.Linux) return false

            return when (targetFormat) {
                TargetFormat.Snap -> {
                    // electron-builder builds snaps with its bundled `app-builder` tool (downloading
                    // its own snap template), and never invokes the `snapcraft` binary — so snapcraft
                    // is not a prerequisite. arm64 stays unsupported because that template
                    // (gnome-3-28-1804 build-snaps) is unavailable for the arch.
                    if (currentArch == Arch.Arm64) {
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
                    if (!isCommandAvailable("flatpak")) {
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

        private fun isCommandAvailable(command: String): Boolean {
            val stdout = ByteArrayOutputStream()
            val stderr = ByteArrayOutputStream()
            return try {
                val result =
                    execOperations.exec { spec ->
                        spec.executable = "sh"
                        spec.args = listOf("-lc", "command -v $command >/dev/null 2>&1")
                        spec.isIgnoreExitValue = true
                        spec.standardOutput = stdout
                        spec.errorOutput = stderr
                    }
                result.exitValue == 0
            } catch (_: Exception) {
                false
            }
        }

        private fun prepareLinuxAfterInstallTemplate(
            outputDir: File,
            silentUpdate: Boolean,
            polkitActions: List<PolkitActionDefinition>,
        ): File? {
            if (currentOS != OS.Linux) return null
            if (targetFormat != TargetFormat.Deb &&
                targetFormat != TargetFormat.Rpm &&
                targetFormat != TargetFormat.Pacman
            ) {
                return null
            }

            val templateFile = outputDir.resolve("after-install-nucleus.tpl")
            val script =
                $$"""
                #!/bin/bash

                if type update-alternatives >/dev/null 2>&1; then
                    # Remove previous link if it doesn't use update-alternatives
                    if [ -L '/usr/bin/${executable}' -a -e '/usr/bin/${executable}' -a "`readlink '/usr/bin/${executable}'`" != '/etc/alternatives/${executable}' ]; then
                        rm -f '/usr/bin/${executable}'
                    fi
                    update-alternatives --install '/usr/bin/${executable}' '${executable}' '/opt/${sanitizedProductName}/${executable}' 100 || ln -sf '/opt/${sanitizedProductName}/${executable}' '/usr/bin/${executable}'
                else
                    ln -sf '/opt/${sanitizedProductName}/${executable}' '/usr/bin/${executable}'
                fi

                SANDBOX_PATH='/opt/${sanitizedProductName}/chrome-sandbox'
                if [ -e "$SANDBOX_PATH" ]; then
                    # Check if user namespaces are supported by the kernel and working with a quick test:
                    if ! { [[ -L /proc/self/ns/user ]] && unshare --user true; }; then
                        # Use SUID chrome-sandbox only on systems without user namespaces:
                        chmod 4755 "$SANDBOX_PATH" || true
                    else
                        chmod 0755 "$SANDBOX_PATH" || true
                    fi
                fi

                if hash update-mime-database 2>/dev/null; then
                    update-mime-database /usr/share/mime || true
                fi

                if hash update-desktop-database 2>/dev/null; then
                    update-desktop-database /usr/share/applications || true
                fi

                # Install apparmor profile. (Ubuntu 24+)
                # First check if the version of AppArmor running on the device supports our profile.
                # This is in order to keep backwards compatibility with Ubuntu 22.04 which does not support abi/4.0.
                # In that case, we just skip installing the profile since the app runs fine without it on 22.04.
                #
                # Those apparmor_parser flags are akin to performing a dry run of loading a profile.
                # https://wiki.debian.org/AppArmor/HowToUse#Dumping_profiles
                #
                # Unfortunately, at the moment AppArmor doesn't have a good story for backwards compatibility.
                # https://askubuntu.com/questions/1517272/writing-a-backwards-compatible-apparmor-profile
                if apparmor_status --enabled > /dev/null 2>&1; then
                  APPARMOR_PROFILE_SOURCE='/opt/${sanitizedProductName}/resources/apparmor-profile'
                  APPARMOR_PROFILE_TARGET='/etc/apparmor.d/${executable}'
                  if apparmor_parser --skip-kernel-load --debug "$APPARMOR_PROFILE_SOURCE" > /dev/null 2>&1; then
                    cp -f "$APPARMOR_PROFILE_SOURCE" "$APPARMOR_PROFILE_TARGET"

                    # Updating the current AppArmor profile is not possible and probably not meaningful in a chroot'ed environment.
                    # Use cases are for example environments where images for clients are maintained.
                    # There, AppArmor might correctly be installed, but live updating makes no sense.
                    if ! { [ -x '/usr/bin/ischroot' ] && /usr/bin/ischroot; } && hash apparmor_parser 2>/dev/null; then
                      # Extra flags taken from dh_apparmor:
                      # > By using '-W -T' we ensure that any abstraction updates are also pulled in.
                      # https://wiki.debian.org/AppArmor/Contribute/FirstTimeProfileImport
                      apparmor_parser --replace --write-cache --skip-read-cache "$APPARMOR_PROFILE_TARGET"
                    fi
                  else
                    echo "Skipping the installation of the AppArmor profile as this version of AppArmor does not seem to support the bundled profile"
                  fi
                fi
                """.trimIndent() + "\n"

            val userScript =
                linuxAfterInstall.orNull
                    ?.asFile
                    ?.takeIf { it.isFile }
                    ?.readText()
            templateFile.writeText(
                LinuxUpdateHelper.composeAfterInstallScript(script, silentUpdate, userScript, polkitActions),
            )
            logger.info("Generated Linux after-install template at: ${templateFile.absolutePath}")
            return templateFile
        }

        /**
         * afterRemove template: removes the polkit policies of silent update and of
         * `linux.polkitActions`, then appends any user after-remove script. Omitted when none is
         * present so electron-builder keeps its default unlink behaviour.
         */
        private fun prepareLinuxAfterRemoveTemplate(
            outputDir: File,
            silentUpdate: Boolean,
            polkitActions: List<PolkitActionDefinition>,
        ): File? {
            if (currentOS != OS.Linux) return null
            if (targetFormat != TargetFormat.Deb &&
                targetFormat != TargetFormat.Rpm &&
                targetFormat != TargetFormat.Pacman
            ) {
                return null
            }
            val userScript =
                linuxAfterRemove.orNull
                    ?.asFile
                    ?.takeIf { it.isFile }
                    ?.readText()
            val composed =
                LinuxUpdateHelper.composeAfterRemoveScript(silentUpdate, userScript, polkitActions) ?: return null
            val templateFile = outputDir.resolve("after-remove-nucleus.tpl")
            templateFile.writeText(composed)
            logger.info("Generated Linux after-remove template at: ${templateFile.absolutePath}")
            return templateFile
        }

        private fun resizeIcon(
            source: BufferedImage,
            width: Int,
            height: Int,
        ): BufferedImage =
            Thumbnails
                .of(source)
                .forceSize(width, height)
                .imageType(BufferedImage.TYPE_INT_ARGB)
                .asBufferedImage()

        private fun resolveExecutableName(): String? =
            resolveLinuxExecutableName(
                targetFormat = targetFormat,
                snapName = distributions?.linux?.snap?.name,
                executableName = executableName.orNull,
            )

        private fun ensureLinuxExecutableAlias(appDir: File) {
            if (currentOS != OS.Linux) return

            val launcherName = packageName.get()

            // jpackage layout: bin/{packageName}
            val jpackageLauncher = appDir.resolve("bin").resolve(launcherName)

            // GraalVM native image layout: executable directly in appDir/
            // The binary name may differ from packageName (e.g. imageName), so
            // look for any executable file in appDir root.
            val graalvmLauncher =
                if (!jpackageLauncher.isFile) {
                    appDir.listFiles()?.firstOrNull { it.isFile && it.canExecute() }
                } else {
                    null
                }

            val launcher = jpackageLauncher.takeIf { it.isFile } ?: graalvmLauncher
            if (launcher == null) {
                logger.warn(
                    "Expected launcher not found at ${jpackageLauncher.absolutePath}. " +
                        "Skipping Linux executable alias creation.",
                )
                return
            }

            val relativePath = launcher.relativeTo(appDir).path

            val aliasName = resolveExecutableName() ?: launcherName.toNpmPackageName()
            val aliasFile = appDir.resolve(aliasName)
            if (aliasFile.exists()) return

            val script =
                $$"""
                #!/usr/bin/env sh
                SCRIPT="$0"
                while [ -L "$SCRIPT" ]; do
                  TARGET="$(readlink "$SCRIPT")"
                  case "$TARGET" in
                    /*) SCRIPT="$TARGET" ;;
                    *) SCRIPT="$(dirname "$SCRIPT")/$TARGET" ;;
                  esac
                done
                DIR="$(cd "$(dirname "$SCRIPT")" && pwd)"
                # electron-builder's AppImage AppRun injects --no-sandbox when unprivileged user
                # namespaces are unavailable (the Ubuntu 24.04+ default), on the assumption the
                # binary is Chromium/Electron. This is a JVM/native app with no such sandbox, and
                # its launcher may abort on the unknown option, so drop the flag before delegating.
                for arg in "$@"; do
                  shift
                  [ "$arg" = "--no-sandbox" ] && continue
                  set -- "$@" "$arg"
                done
                exec "$DIR/$$relativePath" "$@"
                """.trimIndent() + "\n"

            aliasFile.writeText(script)
            // Ensure mode is effectively 0755 to keep launcher visible/runnable for non-root users.
            aliasFile.setReadable(true, false)
            aliasFile.setWritable(false, false)
            aliasFile.setWritable(true, true)
            aliasFile.setExecutable(true, false)
            logger.info("Created Linux launcher alias: ${aliasFile.absolutePath}")
        }

        private fun ensureProjectPackageMetadata(
            outputDir: File,
            distributions: JvmApplicationDistributions,
        ) {
            // Always rewritten: the file is ours, and electron-builder derives the npm name (installer
            // file name, the %APPDATA% dir NSIS deleteAppDataOnUninstall removes) from it, so a copy
            // left by an earlier build would keep a stale packageName.
            val packageJson = File(outputDir, "package.json")

            val normalizedName = (executableName.orNull ?: packageName.get()).toNpmPackageName()
            val normalizedVersion = packageVersion.orNull?.takeIf { it.isNotBlank() } ?: "1.0.0"
            val normalizedDescription =
                distributions.description?.takeIf { it.isNotBlank() }
                    ?: "Packaged desktop application"
            val normalizedAuthor =
                distributions.vendor?.takeIf { it.isNotBlank() }
                    ?: "Unknown"
            val repositoryUrl =
                distributions.publish.github
                    .takeIf { it.enabled }
                    ?.let { github ->
                        val owner = github.owner?.takeIf { value -> value.isNotBlank() }
                        val repo = github.repo?.takeIf { value -> value.isNotBlank() }
                        if (owner != null && repo != null) {
                            "https://github.com/$owner/$repo.git"
                        } else {
                            null
                        }
                    }
            val repositoryField =
                repositoryUrl
                    ?.let { value ->
                        ",\n  \"repository\": \"${value.escapeForJson()}\""
                    }.orEmpty()

            packageJson.writeText(
                """
                {
                  "name": "${normalizedName.escapeForJson()}",
                  "version": "${normalizedVersion.escapeForJson()}",
                  "description": "${normalizedDescription.escapeForJson()}",
                  "author": "${normalizedAuthor.escapeForJson()}",
                  "private": true$repositoryField
                }
                """.trimIndent(),
            )
            logger.info("Generated package metadata for electron-builder: ${packageJson.absolutePath}")
        }

        private fun String.toNpmPackageName(): String =
            lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9._-]"), "-")
                .trim('-')
                .ifBlank { "app" }

        private fun String.escapeForJson(): String =
            replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t")

        /**
         * Removes parasitic executable files that electron-builder may copy from the app-image
         * into the output directory. These raw executables (e.g. java.exe, AppName.exe) are not
         * installers and should not be published as release assets.
         */
        private fun cleanupParasiticFiles(outputDir: File) {
            if (currentOS != OS.Windows) return

            val knownParasitic = setOf("java.exe", "javaw.exe")
            val rawLauncherName = "${packageName.get()}.exe"

            outputDir.listFiles()?.forEach { file ->
                if (!file.isFile) return@forEach
                if (file.name in knownParasitic || file.name.equals(rawLauncherName, ignoreCase = true)) {
                    logger.info("Removing parasitic executable from output: ${file.name}")
                    file.delete()
                }
            }
        }

        /**
         * Removes isolated caches and the task-private app image copy created
         * for parallel-safe builds. Called only after electron-builder finishes.
         */
        private fun cleanupBuildTemporaries(outputDir: File) {
            for (dirName in
                listOf(
                    ".npm-cache",
                    ".npm-prefix",
                    ".electron-builder-cache",
                    ELECTRON_BUILDER_TOOL_DIR_NAME,
                    ".app-image",
                    // electron-builder's build-resources dir: staged AppX assets and PKG install
                    // scripts. Leaving it behind would publish a root-run script next to the .pkg.
                    "build",
                )
            ) {
                val dir = File(outputDir, dirName)
                if (dir.isDirectory && !dir.deleteRecursivelyClearingReadOnly()) {
                    logger.warn("Failed to delete build temporary ${dir.absolutePath}")
                }
            }
            File(outputDir, ".npmrc-user").delete()
            File(outputDir, ".npmrc-global").delete()
        }

        /**
         * Resolves the actual app directory inside the jpackage app-image output.
         *
         * jpackage produces: `<destinationDir>/<packageName>` on Linux/Windows
         *                  or `<destinationDir>/<macBundleName>.app` on macOS.
         */
        private fun resolveAppImageDir(): File {
            val root = appImageRoot.ioFile
            if (!root.isDirectory) {
                throw GradleException("App image directory not found: ${root.absolutePath}")
            }

            val name = packageName.get()
            val bundleName = macBundleName.orNull?.takeIf { it.isNotBlank() }

            // Try the macOS bundle name, then the platform-specific name, then the plain name,
            // then fall back to the single child directory.
            val resolved =
                when {
                    currentOS == OS.MacOS && bundleName != null && root.resolve("$bundleName.app").isDirectory ->
                        root.resolve("$bundleName.app")
                    currentOS == OS.MacOS && root.resolve("$name.app").isDirectory ->
                        root.resolve("$name.app")
                    root.resolve(name).isDirectory -> root.resolve(name)
                    else -> root.listFiles()?.singleOrNull { it.isDirectory }
                }

            return resolved ?: throw GradleException(
                "Unable to locate app image directory. " +
                    "Expected '$name' or '${bundleName ?: name}.app' inside: ${root.absolutePath}",
            )
        }

        /**
         * Name the task-private copy of the app image must carry.
         *
         * On macOS this is `<macBundleName>.app`, which electron-builder's ZIP target archives
         * verbatim and its DMG target reproduces via `productFilename`. Elsewhere the source name is
         * kept as-is.
         */
        private fun resolveWorkingAppDirName(source: File): String {
            if (currentOS != OS.MacOS) return source.name
            val bundleName = macBundleName.orNull?.takeIf { it.isNotBlank() } ?: return source.name
            return "$bundleName.app"
        }

        /**
         * Builds the electron-builder CLI target arguments based on the current OS and target format.
         *
         * electron-builder uses platform flags: `--linux`, `--win`, `--mac`
         * followed by the target type (e.g., `deb`, `nsis`, `dmg`).
         */
        private fun buildElectronBuilderTargets(): List<String> {
            val platformFlag =
                when (currentOS) {
                    OS.Linux -> "--linux"
                    OS.Windows -> "--win"
                    OS.MacOS -> "--mac"
                }

            return listOf(platformFlag, targetFormat.electronBuilderTarget)
        }
    }

/**
 * Resolves the Linux `executableName` handed to electron-builder.
 *
 * For the Snap target, a non-blank [snapName] takes precedence: electron-builder 26.x derives the
 * snap name (`meta/snap.yaml` `name:` and the Snap Store namespace) from the executable name, so it
 * is the only lever that renames the snap independently of `packageName`. See issue #244.
 */
internal fun resolveLinuxExecutableName(
    targetFormat: TargetFormat,
    snapName: String?,
    executableName: String?,
): String? =
    if (targetFormat == TargetFormat.Snap && !snapName.isNullOrBlank()) snapName else executableName

/**
 * Creates a task-private copy of the app image directory so that parallel
 * packaging tasks do not interfere with each other when modifying .cfg files,
 * signing the bundle, or when electron-builder writes into the prepackaged dir.
 *
 * The copy is placed under `<outputDir>/.app-image/<appDirName>` and is cleaned
 * up by [AbstractElectronBuilderPackageTask.cleanupParasiticFiles] after electron-builder finishes.
 */
private fun copyAppImage(
    source: File,
    outputDir: File,
    destinationName: String,
    logger: Logger,
): File {
    val workingRoot = File(outputDir, ".app-image")
    val destination = File(workingRoot, destinationName)
    if (destination.exists()) {
        deleteWithRetry(destination, logger)
    }

    logger.info("Copying app image to task-private working directory: ${destination.absolutePath}")
    val srcPath = source.toPath()
    val destPath = destination.toPath()

    Files.walkFileTree(
        srcPath,
        emptySet(),
        Int.MAX_VALUE,
        object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(
                dir: Path,
                attrs: BasicFileAttributes,
            ): FileVisitResult {
                Files.createDirectories(destPath.resolve(srcPath.relativize(dir)))
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(
                file: Path,
                attrs: BasicFileAttributes,
            ): FileVisitResult {
                val target = destPath.resolve(srcPath.relativize(file))
                if (Files.isSymbolicLink(file)) {
                    Files.createSymbolicLink(target, Files.readSymbolicLink(file))
                } else {
                    Files.copy(
                        file,
                        target,
                        StandardCopyOption.COPY_ATTRIBUTES,
                        StandardCopyOption.REPLACE_EXISTING,
                        LinkOption.NOFOLLOW_LINKS,
                    )
                }
                return FileVisitResult.CONTINUE
            }
        },
    )
    return destination
}

/**
 * Name of the build-local directory holding the provisioned electron-builder toolchain
 * (`package.json`, `package-lock.json`, `node_modules`). Removed by `cleanupBuildTemporaries`.
 */
internal const val ELECTRON_BUILDER_TOOL_DIR_NAME = ".electron-builder-tool"

/**
 * Returns an env map that isolates npm and electron-builder caches to subdirectories
 * of [outputDir]. This prevents EPERM/EBUSY errors on Windows when multiple
 * electron-builder tasks run in parallel and compete for shared caches (npm cache,
 * NSIS downloads, etc.). The prefix is also isolated to avoid npm 11+ ECOMPROMISED
 * errors caused by concurrent npm invocations sharing the global prefix.
 *
 * Additional npm config isolation (userconfig, globalconfig) prevents npm from
 * reading shared config files that could cause lock contention on Windows ARM64.
 */
private fun isolatedCacheEnv(outputDir: File): Map<String, String> {
    val cacheDir = File(outputDir, ".npm-cache").apply { mkdirs() }
    val prefixDir =
        File(outputDir, ".npm-prefix").apply {
            mkdirs()
            File(this, "lib").mkdirs()
        }
    val ebCacheDir = File(outputDir, ".electron-builder-cache").apply { mkdirs() }
    // Per-task .npmrc files prevent npm from reading/writing shared user/global config.
    // They must be separate files — npm rejects loading the same file as both user and global.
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

private fun resolveElectronBuilderEnvironment(
    targetFormat: TargetFormat,
    currentOs: OS,
    currentArchitecture: Arch,
    logger: Logger,
): Map<String, String> {
    val env = mutableMapOf<String, String>()

    // macOS: Nucleus signs the .app and the DMG itself, so electron-builder must never pick a
    // keychain identity on its own and re-sign them
    if (currentOs == OS.MacOS) {
        env["CSC_IDENTITY_AUTO_DISCOVERY"] = "false"
    }

    // Windows: auto-configure SignTool path for electron-builder signing
    val noExternalSignToolConfigured =
        currentOs == OS.Windows &&
            System.getenv("SIGNTOOL_PATH").isNullOrBlank() &&
            System.getenv("WINDOWS_SIGNTOOL_PATH").isNullOrBlank()

    if (noExternalSignToolConfigured) {
        val architectureId =
            when (currentArchitecture) {
                Arch.X64 -> "x64"
                Arch.Arm64 -> "arm64"
            }
        val signToolPath = WindowsKitsLocator.locateSignTool(architectureId)?.absolutePath
        if (signToolPath != null) {
            logger.info("Using Windows SDK SignTool: $signToolPath")
            env["SIGNTOOL_PATH"] = signToolPath
            env["WINDOWS_SIGNTOOL_PATH"] = signToolPath
        }
    }

    // Linux Snap: use destructive mode so snapcraft doesn't require LXD/multipass
    if (currentOs == OS.Linux && targetFormat == TargetFormat.Snap) {
        env["SNAPCRAFT_BUILD_ENVIRONMENT"] = "host"
    }

    return env
}

private const val DELETE_MAX_RETRIES = 5
private const val DELETE_RETRY_DELAY_MS = 1000L

/**
 * Deletes [dir] with retries. On Windows, files may be locked by processes
 * (e.g. a previously launched AppX app or antivirus). Before each retry,
 * attempts to kill any process whose executable resides inside [dir].
 */
private fun deleteWithRetry(
    dir: File,
    logger: Logger,
) {
    for (attempt in 1..DELETE_MAX_RETRIES) {
        // Kill processes that may lock files inside the directory
        killProcessesIn(dir, logger)
        if (dir.deleteRecursivelyClearingReadOnly()) return
        logger.warn("Failed to delete ${dir.absolutePath} (attempt $attempt/$DELETE_MAX_RETRIES)")
        if (attempt < DELETE_MAX_RETRIES) Thread.sleep(DELETE_RETRY_DELAY_MS)
    }
    // Last resort: try once more and throw if it still fails
    if (dir.exists() && !dir.deleteRecursivelyClearingReadOnly()) {
        error("Cannot delete ${dir.absolutePath} after $DELETE_MAX_RETRIES attempts. Is a process locking files?")
    }
}

/**
 * [appId] when it is a plain file name — the only form safe to append to `$APPDATA\` in an
 * `RMDir /r`: an empty name, `.`, `..` or a path separator would target `%APPDATA%` itself or
 * beyond. Anything electron-builder's sanitizer would rewrite is refused as well.
 */
internal fun appDataDirNameOrNull(appId: String): String? =
    appId.takeIf { it.isNotEmpty() && sanitizeFileName(it) == it }

/**
 * Emits the removal of `%APPDATA%\<dirName>` under the exact condition electron-builder's
 * `uninstaller.nsh` removes its own app data directories: `--delete-app-data`, or
 * `deleteAppDataOnUninstall` outside an update. It has to be re-evaluated here because the
 * template computes `$isDeleteAppData` only after `customUnInstall` has run, and the later
 * `customUnInstallSection` hook is never reached by a one-click uninstaller (`quitSuccess`).
 */
internal fun StringBuilder.appendAppDataRemoval(dirName: String) {
    val nsisDirName = dirName.replace("$", "$$")
    appendLine("  # Nucleus: NucleusApp.appId data directory (deleteAppDataOnUninstall)")
    appendLine("  StrCpy \$R2 \"0\"")
    appendLine("  ClearErrors")
    appendLine("  \${GetParameters} \$R0")
    appendLine("  \${GetOptions} \$R0 \"--delete-app-data\" \$R1")
    appendLine("  \${if} \${Errors}")
    appendLine("    \${ifNot} \${isUpdated}")
    appendLine("      StrCpy \$R2 \"1\"")
    appendLine("    \${endIf}")
    appendLine("  \${else}")
    appendLine("    StrCpy \$R2 \"1\"")
    appendLine("  \${endIf}")
    appendLine("  \${if} \$R2 == \"1\"")
    appendLine("    \${if} \$installMode == \"all\"")
    appendLine("      SetShellVarContext current")
    appendLine("    \${endIf}")
    appendLine("    RMDir /r \"\$APPDATA\\$nsisDirName\"")
    appendLine("    \${if} \$installMode == \"all\"")
    appendLine("      SetShellVarContext all")
    appendLine("    \${endIf}")
    appendLine("  \${endIf}")
}

/**
 * [File.deleteRecursively] that first clears the read-only flag of every entry. Windows refuses to
 * delete a read-only file, and jpackage's launcher `.exe` is one — [copyAppImage] keeps that
 * attribute (`COPY_ATTRIBUTES`), so the plain delete left `.app-image` behind and the next build
 * failed to replace it. Symbolic links are left alone: clearing the flag would follow them.
 */
internal fun File.deleteRecursivelyClearingReadOnly(): Boolean {
    walkBottomUp()
        .filter { !Files.isSymbolicLink(it.toPath()) && !it.canWrite() }
        .forEach { it.setWritable(true) }
    return deleteRecursively()
}

/**
 * On Windows, kills any running processes whose executable path is inside [dir].
 */
@Suppress("TooGenericExceptionCaught") // Best effort: any failure to enumerate or kill processes is only logged.
private fun killProcessesIn(
    dir: File,
    logger: Logger,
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
        // Also try taskkill for the app exe name (covers processes launched from installed AppX location)
        dir
            .listFiles()
            ?.filter { it.extension.equals("exe", ignoreCase = true) }
            ?.forEach { exe ->
                try {
                    val rt = Runtime.getRuntime()
                    rt.exec(arrayOf("taskkill", "/F", "/IM", exe.name)).waitFor()
                } catch (_: Exception) {
                    // ignore — process may not be running
                }
            }
        Thread.sleep(DELETE_RETRY_DELAY_MS)
    } catch (e: Exception) {
        logger.warn("Failed to kill locked processes: ${e.message}")
    }
}
