package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.dsl.FileAssociation
import dev.nucleusframework.desktop.application.dsl.MacAppExtension
import dev.nucleusframework.desktop.application.dsl.UrlProtocol
import dev.nucleusframework.desktop.application.internal.asCoreExec
import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.desktop.application.internal.toConfigOrNull
import dev.nucleusframework.desktop.application.internal.toFileAssociationConfigs
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.packaging.DistributionsConfig
import dev.nucleusframework.packaging.GraalvmConfig
import dev.nucleusframework.packaging.GraalvmMacOSConfig
import dev.nucleusframework.packaging.GraalvmStageDistributableRequest
import dev.nucleusframework.packaging.GraalvmWindowsConfig
import dev.nucleusframework.packaging.MacOSConfig
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.PackagingConfig
import dev.nucleusframework.packaging.TargetArch
import dev.nucleusframework.packaging.TargetOs
import dev.nucleusframework.packaging.UrlProtocolConfig
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * Stages the compiled GraalVM native binary into a runnable distributable directory
 * (`<macBundleName>.app` on macOS or `<packageName>/` on Windows/Linux) via
 * [NucleusPackaging.stageGraalvmDistributable].
 */
@DisableCachingByDefault(because = "Assembles and post-processes native distributable directory")
abstract class AbstractPackageGraalvmDistributableTask : AbstractNucleusTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val compiledBinary: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val uberJar: RegularFileProperty

    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val unpackedNativesDir: DirectoryProperty

    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val appResourcesDir: DirectoryProperty

    @get:Input
    abstract val graalvmHome: Property<String>

    @get:Input
    abstract val fallbackAppName: Property<String>

    @get:Input
    abstract val packageName: Property<String>

    @get:Input
    @get:Optional
    abstract val appName: Property<String>

    @get:Input
    abstract val imageName: Property<String>

    @get:Input
    abstract val packageVersion: Property<String>

    @get:Input
    @get:Optional
    abstract val copyright: Property<String>

    @get:Input
    abstract val headless: Property<Boolean>

    @get:Input
    abstract val targetOs: Property<TargetOs>

    @get:Input
    abstract val targetArch: Property<TargetArch>

    // ── macOS bundle & Info.plist settings ──

    @get:Input
    @get:Optional
    abstract val macBundleName: Property<String>

    @get:Input
    @get:Optional
    abstract val macPackageName: Property<String>

    @get:Input
    @get:Optional
    abstract val macBuildVersion: Property<String>

    @get:Input
    @get:Optional
    abstract val macBundleId: Property<String>

    @get:Input
    abstract val macMinimumSystemVersion: Property<String>

    @get:Input
    abstract val macSdkVersion: Property<String>

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val macIconFile: RegularFileProperty

    @get:Input
    @get:Optional
    abstract val macExtraPlistKeysRawXml: Property<String>

    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val macInfoPlistLocalizationsDir: DirectoryProperty

    @get:Input
    abstract val macInfoPlistLocalizedStrings: MapProperty<String, String>

    @get:Input
    internal val macFileAssociations: ListProperty<FileAssociation> =
        objects.listProperty(FileAssociation::class.java).convention(emptyList())

    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val fileAssociationIconFiles: ConfigurableFileCollection

    @get:Input
    abstract val urlProtocols: ListProperty<UrlProtocol>

    @get:Internal
    internal val macAppExtensions: ListProperty<MacAppExtension> =
        objects.listProperty(MacAppExtension::class.java).convention(emptyList())

    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val macAppExtensionFiles: ConfigurableFileCollection

    // ── Windows C runtime settings ──

    @get:Input
    abstract val windowsBundleCRuntime: Property<Boolean>

    @get:Input
    abstract val windowsDlls: ListProperty<String>

    // @InputFiles, not @InputDirectory: a sourceDir missing on this machine (a CI-only path)
    // must only warn, as the Copy task it replaces did, not fail task validation.
    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val windowsCrtSourceDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputRootDir: DirectoryProperty

    /** Stages the native binary, companion runtime libraries, resources, and bundle metadata. */
    @TaskAction
    fun stage() {
        val config =
            PackagingConfig(
                nativeDistributions =
                    DistributionsConfig(
                        packageName = packageName.get(),
                        appName = appName.orNull,
                        packageVersion = packageVersion.get(),
                        copyright = copyright.orNull,
                        urlProtocols =
                            urlProtocols
                                .getOrElse(emptyList())
                                .map { UrlProtocolConfig(it.name, it.schemes) },
                        macOS =
                            MacOSConfig(
                                bundleName = macBundleName.orNull,
                                packageName = macPackageName.orNull,
                                packageVersion = packageVersion.get(),
                                packageBuildVersion = macBuildVersion.orNull,
                                bundleID = macBundleId.orNull,
                                iconFile = macIconFile.orNull?.asFile?.absolutePath,
                                extraPlistKeysRawXml = macExtraPlistKeysRawXml.orNull,
                                infoPlistLocalizationsDir = macInfoPlistLocalizationsDir.orNull?.asFile?.absolutePath,
                                infoPlistLocalizedStrings = macInfoPlistLocalizedStrings.getOrElse(emptyMap()),
                                fileAssociations =
                                    macFileAssociations
                                        .getOrElse(emptyList())
                                        .toFileAssociationConfigs(),
                            ),
                    ),
                graalvm =
                    GraalvmConfig(
                        headless = headless.get(),
                        imageName = imageName.get(),
                        macOS =
                            GraalvmMacOSConfig(
                                minimumSystemVersion = macMinimumSystemVersion.get(),
                                macOsSdkVersion = macSdkVersion.get(),
                            ),
                        windows =
                            GraalvmWindowsConfig(
                                bundleCRuntime = windowsBundleCRuntime.get(),
                                dlls = windowsDlls.getOrElse(emptyList()),
                                sourceDir = windowsCrtSourceDir.orNull?.asFile?.absolutePath,
                            ),
                    ),
            )
        NucleusPackaging.stageGraalvmDistributable(
            config = config,
            request =
                GraalvmStageDistributableRequest(
                    compiledBinary = compiledBinary.get().asFile,
                    uberJar = uberJar.get().asFile,
                    graalvmHome = File(graalvmHome.get()),
                    outputRootDir = outputRootDir.get().asFile,
                    fallbackAppName = fallbackAppName.get(),
                    unpackedNativesDir = unpackedNativesDir.orNull?.asFile,
                    appResourcesDir = appResourcesDir.orNull?.asFile,
                    preparedAppResources = true,
                    imageName = imageName.get(),
                    packageVersion = packageVersion.get(),
                    buildVersion = macBuildVersion.orNull,
                    macBundleName = macBundleName.orNull,
                    macAppExtensions = macAppExtensions.getOrElse(emptyList()).mapNotNull { it.toConfigOrNull() },
                    windowsCrtSourceDir = windowsCrtSourceDir.orNull?.asFile,
                    targetOs = targetOs.get(),
                    targetArch = targetArch.get(),
                ),
            services = logger.asPackagingServices(execOperations.asCoreExec()),
        )
    }
}
