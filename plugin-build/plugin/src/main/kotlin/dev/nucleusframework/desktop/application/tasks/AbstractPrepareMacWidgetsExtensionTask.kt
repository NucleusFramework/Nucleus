package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.dsl.MacWidgetsSettings
import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.desktop.application.internal.toConfig
import dev.nucleusframework.packaging.DistributionsConfig
import dev.nucleusframework.packaging.MacOSConfig
import dev.nucleusframework.packaging.MacWidgetsRequest
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.PackagingConfig
import dev.nucleusframework.packaging.TargetArch
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Assembles the app's widget extension (`NucleusWidgets.appex`) from `macOS { widgets { } }` via
 * [NucleusPackaging.prepareMacWidgetsExtension].
 */
@DisableCachingByDefault(because = "Copies a few files out of a JAR")
abstract class AbstractPrepareMacWidgetsExtensionTask : DefaultTask() {
    @get:Internal
    internal abstract val widgets: Property<MacWidgetsSettings>

    /** What [widgets] writes, as the up-to-date check sees it. */
    @get:Input
    internal val widgetsFingerprint: String
        get() =
            widgets.get().let { settings ->
                settings.appGroup + "|" +
                    settings.definitions.joinToString(";") {
                        "${it.kind}:${it.displayName}:${it.description}:${it.families}"
                    }
            }

    @get:Input
    abstract val appBundleId: Property<String>

    @get:Input
    abstract val appVersion: Property<String>

    /** `aarch64` or `x64`: the architecture of the app being packaged. */
    @get:Input
    abstract val arch: Property<String>

    @get:Classpath
    abstract val runtimeJars: ConfigurableFileCollection

    /** `macOS { entitlementsFile }`, checked for the App Group. */
    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val appEntitlements: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /** Writes the `.appex` and its entitlements into [outputDir]. */
    @TaskAction
    fun assemble() {
        val config =
            PackagingConfig(
                nativeDistributions =
                    DistributionsConfig(
                        macOS = MacOSConfig(widgets = widgets.get().toConfig()),
                    ),
            )
        NucleusPackaging.prepareMacWidgetsExtension(
            config = config,
            request =
                MacWidgetsRequest(
                    appBundleId = appBundleId.get(),
                    appVersion = appVersion.get(),
                    arch = if (arch.get() == "aarch64") TargetArch.Arm64 else TargetArch.X64,
                    runtimeJars = runtimeJars.files.toList(),
                    outputDir = outputDir.get().asFile,
                    appEntitlementsFile = appEntitlements.orNull?.asFile,
                ),
            services = logger.asPackagingServices(),
        )
    }
}
