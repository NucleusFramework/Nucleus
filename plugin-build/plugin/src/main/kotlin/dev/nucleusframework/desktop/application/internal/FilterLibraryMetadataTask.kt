package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.NucleusPackaging
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/**
 * Gradle task wrapper delegating L1 library GraalVM reachability metadata filtering to
 * [NucleusPackaging.filterGraalvmLibraryMetadata].
 */
@CacheableTask
abstract class FilterLibraryMetadataTask : DefaultTask() {
    @get:Input
    abstract val headless: Property<Boolean>

    /** The runtime classpath JARs/dirs to check for conditional library presence. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val runtimeClasspath: ConfigurableFileCollection

    /**
     * Feature version of the JDK native-image runs on (see [javaFeatureVersion]). Multi-release
     * JARs count a package as present only when a class of it exists for that JDK.
     */
    @get:Input
    abstract val targetJavaVersion: Property<Int>

    /** Output directory where the merged `reachability-metadata.json` is written. */
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /** Filters and merges L1 library metadata into `reachability-metadata.json` in [outputDir]. */
    @TaskAction
    fun filter() {
        NucleusPackaging.filterGraalvmLibraryMetadata(
            jars = runtimeClasspath.files.toList(),
            targetJavaVersion = targetJavaVersion.get(),
            headless = headless.get(),
            outputDir = outputDir.get().asFile,
            services = logger.asPackagingServices(),
        )
    }
}
