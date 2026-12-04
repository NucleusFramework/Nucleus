/*
 * Copyright 2020-2021 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.dsl.AdditionalLauncher
import dev.nucleusframework.desktop.application.dsl.FileAssociation
import dev.nucleusframework.desktop.application.dsl.LaunchAgentDefinition
import dev.nucleusframework.desktop.application.dsl.MacAppExtension
import dev.nucleusframework.desktop.application.dsl.MacOSSigningSettings
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import dev.nucleusframework.desktop.application.dsl.UrlProtocol
import dev.nucleusframework.desktop.application.internal.JvmRuntimeProperties
import dev.nucleusframework.desktop.application.internal.NucleusProperties
import dev.nucleusframework.desktop.application.internal.asCoreExec
import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.desktop.application.internal.executableTypeValue
import dev.nucleusframework.desktop.application.internal.files.nucleusNativeDir
import dev.nucleusframework.desktop.application.internal.toConfigOrNull
import dev.nucleusframework.desktop.application.internal.toFileAssociationConfigs
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.internal.utils.Arch
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentArch
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.internal.utils.delete
import dev.nucleusframework.internal.utils.ioFile
import dev.nucleusframework.internal.utils.ioFileOrNull
import dev.nucleusframework.internal.utils.notNullProperty
import dev.nucleusframework.internal.utils.nullableProperty
import dev.nucleusframework.packaging.AdditionalLauncherConfig
import dev.nucleusframework.packaging.AppImageRequest
import dev.nucleusframework.packaging.CalendarIntervalConfig
import dev.nucleusframework.packaging.DistributionsConfig
import dev.nucleusframework.packaging.LaunchAgentConfig
import dev.nucleusframework.packaging.LinuxConfig
import dev.nucleusframework.packaging.MacOSConfig
import dev.nucleusframework.packaging.MacOSSigningConfig
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.PackagingConfig
import dev.nucleusframework.packaging.TargetArch
import dev.nucleusframework.packaging.TargetOs
import dev.nucleusframework.packaging.UrlProtocolConfig
import dev.nucleusframework.packaging.WindowsConfig
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.LocalState
import org.gradle.api.tasks.Nested
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File
import java.util.concurrent.Callable
import javax.inject.Inject

/**
 * Creates a jpackage app-image (the self-contained application directory with bundled JVM runtime)
 * via [NucleusPackaging.createAppImage].
 *
 * All final packaging into installer formats (DMG, DEB, RPM, NSIS, etc.) is handled by
 * electron-builder via [AbstractElectronBuilderPackageTask].
 */
@DisableCachingByDefault(because = "Depends on external jpackage tool")
@Suppress("UnnecessaryAbstractClass")
abstract class AbstractJPackageTask
    @Inject
    constructor(
        @get:Input
        val targetFormat: TargetFormat,
    ) : AbstractNucleusTask() {
        @get:OutputDirectory
        val destinationDir: DirectoryProperty = objects.directoryProperty()

        @get:Input
        @get:Optional
        val freeArgs: ListProperty<String> = objects.listProperty(String::class.java)

        @get:Internal
        val javaHome: Property<String> =
            objects.notNullProperty<String>().apply {
                set(providers.systemProperty("java.home"))
            }

        @get:LocalState
        protected val workingDir: Provider<Directory> = project.layout.buildDirectory.dir("compose/tmp/$name")

        @get:InputFiles
        @get:Classpath
        val files: ConfigurableFileCollection = objects.fileCollection()

        @get:Input
        val mangleJarFilesNames: Property<Boolean> = objects.notNullProperty(true)

        @get:Input
        val packageFromUberJar: Property<Boolean> = objects.notNullProperty(false)

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.NONE)
        val classpathOrderFile: RegularFileProperty = objects.fileProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val iconFile: RegularFileProperty = objects.fileProperty()

        @get:Input
        val launcherMainClass: Property<String> = objects.notNullProperty()

        @get:InputFile
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val launcherMainJar: RegularFileProperty = objects.fileProperty()

        @get:Input
        @get:Optional
        val launcherArgs: ListProperty<String> = objects.listProperty(String::class.java)

        @get:Input
        @get:Optional
        val launcherJvmArgs: ListProperty<String> = objects.listProperty(String::class.java)

        @get:Input
        val packageName: Property<String> = objects.notNullProperty()

        @get:Input
        @get:Optional
        val appName: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val macBundleName: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val packageDescription: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val packageCopyright: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val packageVendor: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val packageVersion: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val macPackageName: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val macDockName: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val macAppStore: Property<Boolean> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val macAppCategory: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        val macMinimumSystemVersion: Property<String> = objects.nullableProperty()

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
        val packageBuildVersion: Property<String> = objects.nullableProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val macProvisioningProfile: RegularFileProperty = objects.fileProperty()

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.ABSOLUTE)
        val macRuntimeProvisioningProfile: RegularFileProperty = objects.fileProperty()

        @get:Input
        internal val macAppLinkHosts: ListProperty<String> =
            objects.listProperty(String::class.java).convention(emptyList())

        @get:Input
        @get:Optional
        val winConsole: Property<Boolean> = objects.nullableProperty()

        @get:Input
        val winCRuntimeDlls: ListProperty<String> = objects.listProperty(String::class.java)

        @get:InputDirectory
        @get:Optional
        @get:PathSensitive(PathSensitivity.RELATIVE)
        val runtimeImage: DirectoryProperty = objects.directoryProperty()

        @get:Input
        @get:Optional
        internal val nonValidatedMacBundleID: Property<String> = objects.nullableProperty()

        @get:Input
        @get:Optional
        internal val macExtraPlistKeysRawXml: Property<String> = objects.nullableProperty()

        @get:InputDirectory
        @get:Optional
        @get:PathSensitive(PathSensitivity.RELATIVE)
        internal val macInfoPlistLocalizationsDir: DirectoryProperty = objects.directoryProperty()

        @get:Input
        internal val macInfoPlistLocalizedStrings: MapProperty<String, String> =
            objects.mapProperty(String::class.java, String::class.java).convention(emptyMap())

        @get:InputFile
        @get:Optional
        @get:PathSensitive(PathSensitivity.NONE)
        val javaRuntimePropertiesFile: RegularFileProperty = objects.fileProperty()

        @get:Input
        internal val fileAssociations: SetProperty<FileAssociation> = objects.setProperty(FileAssociation::class.java)

        @get:Input
        internal val urlProtocols: ListProperty<UrlProtocol> = objects.listProperty(UrlProtocol::class.java)

        @get:InputDirectory
        @get:Optional
        @get:PathSensitive(PathSensitivity.RELATIVE)
        internal val macLayeredIcons: DirectoryProperty = objects.directoryProperty()

        @get:Input
        internal val macLaunchAgents: ListProperty<LaunchAgentDefinition> =
            objects.listProperty(LaunchAgentDefinition::class.java).convention(emptyList())

        @get:Internal
        internal val macAppExtensions: ListProperty<MacAppExtension> =
            objects.listProperty(MacAppExtension::class.java).convention(emptyList())

        @get:InputFiles
        @get:Optional
        @get:PathSensitive(PathSensitivity.RELATIVE)
        internal val macAppExtensionFiles: ConfigurableFileCollection = objects.fileCollection()

        @get:Input
        @get:Optional
        val macOsSdkVersion: Property<String> = objects.nullableProperty()

        @get:Input
        val sandboxingEnabled: Property<Boolean> = objects.notNullProperty(false)

        @get:Input
        internal val nucleusNativeDir: Property<String> =
            objects.notNullProperty(nucleusNativeDir(currentOS, currentArch))

        @get:Nested
        internal val additionalLaunchers: ListProperty<AdditionalLauncher> =
            objects.listProperty(AdditionalLauncher::class.java)

        @get:Optional
        @get:Nested
        internal var nonValidatedMacSigningSettings: MacOSSigningSettings? = null

        @get:Internal
        val appResourcesDir: DirectoryProperty = objects.directoryProperty()

        @get:InputFiles
        @get:PathSensitive(PathSensitivity.RELATIVE)
        internal val appResourcesFiles: ConfigurableFileCollection =
            objects.fileCollection().from(
                Callable {
                    appResourcesDir.orNull?.asFileTree ?: emptyList<File>()
                },
            )

        @get:Internal
        internal val packagingConfig: Property<PackagingConfig> = objects.nullableProperty()

        @get:Internal
        internal val fallbackAppName: Property<String> = objects.nullableProperty()

        @get:Internal
        internal val fallbackVersion: Property<String> = objects.nullableProperty()

        @get:Internal
        internal val projectDirPath: Property<File> = objects.nullableProperty()

        @get:Internal
        internal val rootProjectDirPath: Property<File> = objects.nullableProperty()

        /** Builds the jpackage app-image into [destinationDir] via [NucleusPackaging.createAppImage]. */
        @TaskAction
        fun run() {
            val classpathOrder =
                classpathOrderFile.ioFileOrNull
                    ?.takeIf { it.isFile }
                    ?.readLines()
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    .orEmpty()
            val jdkMajorVersion =
                javaRuntimePropertiesFile.ioFileOrNull
                    ?.takeIf { it.isFile }
                    ?.let { JvmRuntimeProperties.readFromFile(it).majorVersion }
            val work = workingDir.ioFile

            try {
                val result =
                    NucleusPackaging.createAppImage(
                        config = effectivePackagingConfig(),
                        request =
                            AppImageRequest(
                                preparedJars = files.files.toList(),
                                mainJar = launcherMainJar.ioFile,
                                mainClass = launcherMainClass.get(),
                                runtimeImageDir = runtimeImage.ioFile,
                                javaHome = File(javaHome.get()),
                                outputDir = destinationDir.ioFile,
                                workDir = work,
                                fallbackAppName = fallbackAppName.orNull ?: packageName.get(),
                                projectDir = projectDirPath.orNull,
                                appResourcesDir = appResourcesDir.ioFileOrNull,
                                sandboxed = sandboxingEnabled.get(),
                                targetOs = TargetOs.current(),
                                targetArch = TargetArch.current(),
                                mangleJarFilesNames = mangleJarFilesNames.get(),
                                packageFromUberJar = packageFromUberJar.get(),
                                classpathOrder = classpathOrder,
                                executableType = targetFormat.executableTypeValue,
                                jdkMajorVersion = jdkMajorVersion,
                                packageNameOverride = packageName.get(),
                                appVersionOverride = packageVersion.orNull,
                                buildVersionOverride = packageBuildVersion.orNull,
                                fallbackVersion = fallbackVersion.orNull,
                                packageDescriptionOverride = packageDescription.orNull,
                                macBundleNameOverride = macBundleName.orNull,
                                macAppStoreOverride = macAppStore.orNull,
                                macKeychainSearchDirs =
                                    listOfNotNull(projectDirPath.orNull, rootProjectDirPath.orNull),
                                extraJpackageArgs = freeArgs.orNull.orEmpty(),
                                verbose = verbose.get(),
                            ),
                        services = logger.asPackagingServices(runExternalTool.asCoreExec()),
                    )
                logger.lifecycle("The distribution is written to ${result.appDir.canonicalPath}")
            } finally {
                if (!NucleusProperties.preserveWorkingDir(providers).get()) {
                    fileOperations.delete(workingDir)
                }
            }
        }

        private fun effectivePackagingConfig(): PackagingConfig {
            val base = packagingConfig.orNull ?: fallbackPackagingConfig()
            val dist = base.nativeDistributions
            val mac = dist.macOS
            val resolvedExtensions =
                macAppExtensions.get().mapNotNull { it.toConfigOrNull() }.ifEmpty { mac.appExtensions }
            val resolvedSigning =
                nonValidatedMacSigningSettings?.let { s ->
                    MacOSSigningConfig(
                        sign = s.sign.getOrElse(false),
                        identity = s.identity.orNull,
                        keychain = s.keychain.orNull,
                        prefix = s.prefix.orNull,
                    )
                } ?: mac.signing
            val resolvedWinDlls =
                if (winCRuntimeDlls.isPresent) winCRuntimeDlls.get() else dist.windows.cRuntimeDlls

            return base.copy(
                nativeDistributions =
                    dist.copy(
                        macOS =
                            mac.copy(
                                iconFile =
                                    iconFile.ioFileOrNull?.takeIf { currentOS == OS.MacOS }?.absolutePath
                                        ?: mac.iconFile,
                                entitlementsFile =
                                    macEntitlementsFile.ioFileOrNull?.absolutePath ?: mac.entitlementsFile,
                                runtimeEntitlementsFile =
                                    macRuntimeEntitlementsFile.ioFileOrNull?.absolutePath
                                        ?: mac.runtimeEntitlementsFile,
                                provisioningProfile =
                                    macProvisioningProfile.ioFileOrNull?.absolutePath ?: mac.provisioningProfile,
                                runtimeProvisioningProfile =
                                    macRuntimeProvisioningProfile.ioFileOrNull?.absolutePath
                                        ?: mac.runtimeProvisioningProfile,
                                signing = resolvedSigning,
                                appExtensions = resolvedExtensions,
                            ),
                        linux =
                            dist.linux.copy(
                                iconFile =
                                    iconFile.ioFileOrNull?.takeIf { currentOS == OS.Linux }?.absolutePath
                                        ?: dist.linux.iconFile,
                            ),
                        windows =
                            dist.windows.copy(
                                iconFile =
                                    iconFile.ioFileOrNull?.takeIf { currentOS == OS.Windows }?.absolutePath
                                        ?: dist.windows.iconFile,
                                cRuntimeDlls = resolvedWinDlls,
                            ),
                    ),
            )
        }

        private fun fallbackPackagingConfig(): PackagingConfig {
            val macExtensions = macAppExtensions.get().mapNotNull { it.toConfigOrNull() }
            val launchAgents =
                macLaunchAgents.get().map { def ->
                    val spec = def.toSpec()
                    LaunchAgentConfig(
                        label = spec.label,
                        programArguments = spec.programArguments,
                        runAtLoad = spec.runAtLoad,
                        keepAlive = spec.keepAlive,
                        startInterval = spec.startInterval,
                        bundleProgram = spec.bundleProgram,
                        processType = spec.processType,
                        calendarIntervals =
                            spec.calendarIntervals.map {
                                CalendarIntervalConfig(it.month, it.day, it.weekday, it.hour, it.minute)
                            },
                    )
                }
            val signing =
                nonValidatedMacSigningSettings?.let { s ->
                    MacOSSigningConfig(
                        sign = s.sign.getOrElse(false),
                        identity = s.identity.orNull,
                        keychain = s.keychain.orNull,
                        prefix = s.prefix.orNull,
                    )
                } ?: MacOSSigningConfig()
            val associations = fileAssociations.get().toFileAssociationConfigs()
            val protocols = urlProtocols.get().map { UrlProtocolConfig(it.name, it.schemes.toList()) }
            return PackagingConfig(
                mainClass = launcherMainClass.orNull,
                args = launcherArgs.orNull.orEmpty(),
                additionalLaunchers =
                    additionalLaunchers.get().map { launcher ->
                        AdditionalLauncherConfig(
                            name = launcher.name,
                            mainClass = launcher.mainClass,
                            args = launcher.args?.toList().orEmpty(),
                            jvmArgs = launcher.jvmArgs?.toList().orEmpty(),
                            iconFile = launcher.icon.orNull?.asFile?.absolutePath,
                            winConsole = launcher.winConsole,
                            appVersion = launcher.appVersion,
                            module = launcher.module,
                            mainJar = launcher.mainJar,
                        )
                    },
                nativeDistributions =
                    DistributionsConfig(
                        packageName = packageName.orNull,
                        appName = appName.orNull,
                        packageVersion = packageVersion.orNull,
                        description = packageDescription.orNull,
                        copyright = packageCopyright.orNull,
                        vendor = packageVendor.orNull,
                        appLinks = macAppLinkHosts.get(),
                        urlProtocols = protocols,
                        macOS =
                            MacOSConfig(
                                packageName = macPackageName.orNull,
                                bundleName = macBundleName.orNull,
                                bundleID = nonValidatedMacBundleID.orNull,
                                packageBuildVersion = packageBuildVersion.orNull,
                                appCategory = macAppCategory.orNull,
                                minimumSystemVersion = macMinimumSystemVersion.orNull,
                                dockName = macDockName.orNull,
                                iconFile = iconFile.ioFileOrNull?.takeIf { currentOS == OS.MacOS }?.absolutePath,
                                layeredIconDir = macLayeredIcons.ioFileOrNull?.absolutePath,
                                entitlementsFile = macEntitlementsFile.ioFileOrNull?.absolutePath,
                                runtimeEntitlementsFile = macRuntimeEntitlementsFile.ioFileOrNull?.absolutePath,
                                provisioningProfile = macProvisioningProfile.ioFileOrNull?.absolutePath,
                                runtimeProvisioningProfile = macRuntimeProvisioningProfile.ioFileOrNull?.absolutePath,
                                extraPlistKeysRawXml = macExtraPlistKeysRawXml.orNull,
                                infoPlistLocalizationsDir = macInfoPlistLocalizationsDir.ioFileOrNull?.absolutePath,
                                infoPlistLocalizedStrings = macInfoPlistLocalizedStrings.get(),
                                macOsSdkVersion = macOsSdkVersion.orNull,
                                signing = signing,
                                launchAgents = launchAgents,
                                appExtensions = macExtensions,
                                fileAssociations = associations.takeIf { currentOS == OS.MacOS }.orEmpty(),
                            ),
                        linux =
                            LinuxConfig(
                                iconFile = iconFile.ioFileOrNull?.takeIf { currentOS == OS.Linux }?.absolutePath,
                                fileAssociations = associations.takeIf { currentOS == OS.Linux }.orEmpty(),
                            ),
                        windows =
                            WindowsConfig(
                                iconFile = iconFile.ioFileOrNull?.takeIf { currentOS == OS.Windows }?.absolutePath,
                                console = winConsole.orNull ?: false,
                                cRuntimeDlls = winCRuntimeDlls.get(),
                                fileAssociations = associations.takeIf { currentOS == OS.Windows }.orEmpty(),
                            ),
                    ),
            )
        }
    }

/**
 * Whether [fileName] (a jar entry's last path segment) is a Skiko native, its
 * `.sha256`, or the Windows-only ICU data, that [os] / [arch] never loads.
 * Delegates to `:core`'s shared implementation.
 */
internal fun isForeignSkikoNative(
    fileName: String,
    os: OS = currentOS,
    arch: Arch = currentArch,
): Boolean =
    dev.nucleusframework.desktop.application.internal.files
        .isForeignSkikoNative(fileName, os, arch)
