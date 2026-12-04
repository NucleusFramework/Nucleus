/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.dsl.JvmApplicationDistributions
import dev.nucleusframework.desktop.application.dsl.MacAppExtension
import dev.nucleusframework.desktop.application.dsl.MacOSSigningSettings
import dev.nucleusframework.desktop.application.dsl.PublishMode
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.internal.asCoreExec
import dev.nucleusframework.desktop.application.internal.asNucleusLogger
import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.desktop.application.internal.toConfigOrNull
import dev.nucleusframework.desktop.application.internal.toDistributionsConfig
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.ioFile
import dev.nucleusframework.internal.utils.notNullProperty
import dev.nucleusframework.internal.utils.nullableProperty
import dev.nucleusframework.packaging.ExperimentalNucleusPackagingApi
import dev.nucleusframework.packaging.MacOSSigningConfig
import dev.nucleusframework.packaging.NodeJsConfig
import dev.nucleusframework.packaging.NodeResolveRequest
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.NucleusToolchains
import dev.nucleusframework.packaging.PackageInstallerRequest
import dev.nucleusframework.packaging.PackagingConfig
import dev.nucleusframework.packaging.PackagingServices
import dev.nucleusframework.packaging.ResolveInstallerInputsRequest
import dev.nucleusframework.packaging.TargetArch
import dev.nucleusframework.packaging.TargetOs
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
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
import java.io.File
import javax.inject.Inject

/**
 * Gradle task that packages a pre-built app-image into a distributable installer or archive
 * for [targetFormat] by delegating to [NucleusPackaging.packageInstaller].
 */
@DisableCachingByDefault(because = "Depends on external electron-builder tool")
@OptIn(ExperimentalNucleusPackagingApi::class)
abstract class AbstractElectronBuilderPackageTask
    @Inject
    constructor(
        @get:Input val targetFormat: TargetFormat,
    ) : AbstractNucleusTask() {
        private val projectDir: File = project.projectDir
        private val rootProjectDir: File = project.rootProject.projectDir

        @get:InputDirectory
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val appImageRoot: DirectoryProperty = objects.directoryProperty()

        @get:OutputDirectory
        val destinationDir: DirectoryProperty = objects.directoryProperty()

        @get:Input
        val packageName: Property<String> = objects.notNullProperty()

        /**
         * The runtime's `NucleusApp.appId`, used on Windows by `deleteAppDataOnUninstall` to clean
         * up `%APPDATA%\<appId>` even when electron-builder derives a different product directory.
         */
        @get:Input
        @get:Optional
        val runtimeAppId: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val packageVersion: Property<String> = objects.nullableProperty()

        /** Resolved executable path inside Flathub metadata (`bin/<pkg>` or GraalVM binary name). */
        @get:Input
        @get:Optional
        val flathubExecutable: Property<String> = objects.nullableProperty()

        /** Release version written to Flathub metainfo. */
        @get:Input
        @get:Optional
        val flathubReleaseVersion: Property<String> = objects.nullableProperty()

        /** Release date (`YYYY-MM-DD`) written to Flathub metainfo. */
        @get:Input
        @get:Optional
        val flathubReleaseDate: Property<String> = objects.nullableProperty()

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

        /** Name of the macOS `.app` bundle directory, without the `.app` extension. */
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
            get() = resolveInputs()?.settingsFingerprint.orEmpty()

        /** The files the electron-builder config of [packagingSettings] points at. */
        @get:InputFiles
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        internal val packagingFiles: ConfigurableFileCollection
            get() = objects.fileCollection().from(resolveInputs()?.referencedFiles.orEmpty())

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

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val macProvisioningProfile: RegularFileProperty = objects.fileProperty()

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

        /** Packages the pre-built app-image into [destinationDir] via [NucleusPackaging.packageInstaller]. */
        @TaskAction
        fun run() {
            val dist =
                requireNotNull(this.distributions) {
                    "distributions must be set on AbstractElectronBuilderPackageTask"
                }

            if (!targetFormat.isCompatibleWithCurrentOS) {
                logger.lifecycle(
                    "Skipping ${targetFormat.name} packaging: not compatible with current OS ($currentOS)",
                )
                return
            }

            val root = appImageRoot.ioFile
            if (!root.isDirectory) {
                throw GradleException("App image directory not found: ${root.absolutePath}")
            }

            val outputDir = destinationDir.ioFile
            invokePackageInstaller(dist, root, outputDir)
            logger.lifecycle("nucleus builder package written to ${outputDir.canonicalPath}")
        }

        private fun invokePackageInstaller(
            dist: JvmApplicationDistributions,
            root: File,
            outputDir: File,
        ) {
            val nodeToolchain = resolveNodeJs()
            val config = toEffectivePackagingConfig(dist)
            val resolvedArch = resolveTargetArch()
            val publishOverride =
                publishMode.orNull?.let { modeId ->
                    PublishMode.entries.firstOrNull { it.id == modeId }
                }

            try {
                NucleusPackaging.packageInstaller(
                    config = config,
                    request =
                        PackageInstallerRequest(
                            appImageRoot = root,
                            outputDir = outputDir,
                            targetFormat = targetFormat,
                            nodeExecutable = nodeToolchain.node,
                            npmExecutable = nodeToolchain.npm,
                            fallbackPackageName = packageName.get(),
                            projectDir = projectDir,
                            publishMode = publishOverride,
                            targetOs = currentTargetOs(),
                            targetArch = resolvedArch,
                            executableName = executableName.orNull,
                            runtimeAppId = runtimeAppId.orNull,
                            macBundleName = macBundleName.orNull,
                            packageVersion = packageVersion.orNull,
                            startupWMClass = startupWMClass.orNull,
                            sandboxed = macAppStore.orNull,
                            cleanToolDir = true,
                            allowDirectAppImageRoot = false,
                            macEntitlementsFile = macEntitlementsFile.orNull?.asFile,
                            macRuntimeEntitlementsFile = macRuntimeEntitlementsFile.orNull?.asFile,
                            keychainSearchDirs = listOf(projectDir, rootProjectDir),
                            flathubIconFile = flathubIcon.orNull?.asFile,
                            flathubFallbackExecutable = flathubExecutable.orNull,
                            flathubReleaseVersionOverride = flathubReleaseVersion.orNull,
                            flathubReleaseDateOverride = flathubReleaseDate.orNull,
                            windowsIconFallback = windowsIconFile.orNull?.asFile,
                            linuxIconFallback = linuxIconFile.orNull?.asFile,
                        ),
                    services = logger.asPackagingServices(execOperations.asCoreExec()),
                )
            } catch (e: IllegalStateException) {
                throw GradleException(e.message ?: "Packaging failed for ${targetFormat.name}", e)
            } catch (e: IllegalArgumentException) {
                throw GradleException(e.message ?: "Invalid packaging arguments for ${targetFormat.name}", e)
            }
        }

        private fun resolveInputs() =
            distributions?.takeIf { targetFormat.isCompatibleWithCurrentOS }?.let { dist ->
                NucleusPackaging.resolveInstallerInputs(
                    config = toEffectivePackagingConfig(dist),
                    request =
                        ResolveInstallerInputsRequest(
                            targetFormat = targetFormat,
                            fallbackPackageName = packageName.orNull ?: "app",
                            projectDir = projectDir,
                            targetArch = resolveTargetArch(),
                            executableName = executableName.orNull,
                            macBundleName = macBundleName.orNull,
                            startupWMClass = startupWMClass.orNull,
                            redactSecrets = true,
                        ),
                )
            }

        private fun resolveTargetArch(): TargetArch =
            if (targetArch.get() == TargetArch.Arm64.id || targetArch.get() == "aarch64") {
                TargetArch.Arm64
            } else {
                TargetArch.X64
            }

        private fun toEffectivePackagingConfig(dist: JvmApplicationDistributions): PackagingConfig {
            val baseDist = dist.toDistributionsConfig()
            val taskExtensions = macAppExtensions.get().mapNotNull { it.toConfigOrNull() }
            val taskSigning =
                nonValidatedMacSigningSettings?.let { s ->
                    MacOSSigningConfig(
                        sign = s.sign.getOrElse(false),
                        identity = s.identity.orNull,
                        keychain = s.keychain.orNull,
                        prefix = s.prefix.orNull,
                    )
                }
            return PackagingConfig(
                nativeDistributions =
                    baseDist.copy(
                        appLinks = macAppLinkHosts.get().ifEmpty { baseDist.appLinks },
                        macOS =
                            baseDist.macOS.copy(
                                bundleID = nonValidatedMacBundleID.orNull ?: baseDist.macOS.bundleID,
                                provisioningProfile =
                                    macProvisioningProfile.orNull?.asFile?.absolutePath
                                        ?: baseDist.macOS.provisioningProfile,
                                signing = taskSigning ?: baseDist.macOS.signing,
                                pkg =
                                    baseDist.macOS.pkg.copy(
                                        preInstallScript =
                                            macPkgPreInstall.orNull?.asFile?.absolutePath
                                                ?: baseDist.macOS.pkg.preInstallScript,
                                        postInstallScript =
                                            macPkgPostInstall.orNull?.asFile?.absolutePath
                                                ?: baseDist.macOS.pkg.postInstallScript,
                                    ),
                                appExtensions =
                                    taskExtensions.ifEmpty { baseDist.macOS.appExtensions },
                            ),
                        linux =
                            baseDist.linux.copy(
                                afterInstall =
                                    linuxAfterInstall.orNull?.asFile?.absolutePath
                                        ?: baseDist.linux.afterInstall,
                                afterRemove =
                                    linuxAfterRemove.orNull?.asFile?.absolutePath
                                        ?: baseDist.linux.afterRemove,
                                beforeInstall =
                                    linuxBeforeInstall.orNull?.asFile?.absolutePath
                                        ?: baseDist.linux.beforeInstall,
                                beforeRemove =
                                    linuxBeforeRemove.orNull?.asFile?.absolutePath
                                        ?: baseDist.linux.beforeRemove,
                            ),
                        windows =
                            baseDist.windows.copy(
                                appx =
                                    baseDist.windows.appx.copy(
                                        storeLogo =
                                            appxStoreLogo.orNull?.asFile?.absolutePath
                                                ?: baseDist.windows.appx.storeLogo,
                                        square44x44Logo =
                                            appxSquare44x44Logo.orNull?.asFile?.absolutePath
                                                ?: baseDist.windows.appx.square44x44Logo,
                                        square150x150Logo =
                                            appxSquare150x150Logo.orNull?.asFile?.absolutePath
                                                ?: baseDist.windows.appx.square150x150Logo,
                                        wide310x150Logo =
                                            appxWide310x150Logo.orNull?.asFile?.absolutePath
                                                ?: baseDist.windows.appx.wide310x150Logo,
                                    ),
                            ),
                    ),
            )
        }

        private fun resolveNodeJs() =
            NucleusToolchains.resolveNode(
                request =
                    NodeResolveRequest(
                        config =
                            NodeJsConfig(
                                version = nodeVersion.get(),
                                autoDownload = nodeAutoDownload.get(),
                                installDir = nodeInstallDir.orNull,
                                customPath = customNodePath.orNull,
                            ),
                        preferSystemPath = false,
                        fallbackToSystemPathOnDownloadError = true,
                    ),
                services =
                    PackagingServices(
                        logger = logger.asNucleusLogger(),
                        processExecutor = execOperations.asCoreExec(),
                    ),
            )

        private fun currentTargetOs(): TargetOs =
            when (currentOS) {
                OS.Linux -> TargetOs.Linux
                OS.MacOS -> TargetOs.MacOS
                OS.Windows -> TargetOs.Windows
            }
    }
