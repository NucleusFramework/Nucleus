package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.packaging.GraalvmConfig
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.PackagingConfig
import dev.nucleusframework.packaging.TargetOs
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

/**
 * Generates L3 platform reachability metadata (AWT/Java2D/font entries and optional [mainClass])
 * for [targetOs] into [outputDir] via [NucleusPackaging.generateGraalvmPlatformMetadata].
 */
@CacheableTask
abstract class AbstractGenerateGraalvmPlatformMetadataTask : DefaultTask() {
    @get:Input
    abstract val headless: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val mainClass: Property<String>

    @get:Input
    abstract val targetOs: Property<TargetOs>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /** Writes `reachability-metadata.json` for [targetOs] into [outputDir]. */
    @TaskAction
    fun generate() {
        val resolvedMainClass = mainClass.orNull?.takeIf { it.isNotBlank() }
        NucleusPackaging.generateGraalvmPlatformMetadata(
            config =
                PackagingConfig(
                    mainClass = resolvedMainClass,
                    graalvm = GraalvmConfig(headless = headless.get()),
                ),
            outputDir = outputDir.get().asFile,
            mainClass = resolvedMainClass,
            targetOs = targetOs.get(),
            services = logger.asPackagingServices(),
        )
    }
}
