package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.NucleusPackaging
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Gradle task wrapper delegating project resource glob generation to
 * [NucleusPackaging.generateGraalvmProjectResources].
 */
@CacheableTask
abstract class GenerateProjectResourceMetadataTask : DefaultTask() {
    /** The project's resource source directories (already resolved at configuration time). */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val resourceDirs: ConfigurableFileCollection

    /** Output directory where `reachability-metadata.json` is written. */
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /** Writes `reachability-metadata.json` to [outputDir] with one glob per top-level entry. */
    @TaskAction
    fun generate() {
        NucleusPackaging.generateGraalvmProjectResources(
            resourceDirs = resourceDirs.files.toList(),
            outputDir = outputDir.get().asFile,
            services = logger.asPackagingServices(),
        )
    }
}
