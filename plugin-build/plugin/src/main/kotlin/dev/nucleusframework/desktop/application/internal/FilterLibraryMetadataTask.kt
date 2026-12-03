package dev.nucleusframework.desktop.application.internal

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
 * Filters per-library GraalVM metadata based on the runtime classpath and merges
 * the result into a single `reachability-metadata.json`.
 *
 * Each per-library file lives in `nucleus/graalvm/library-metadata/` inside the plugin
 * JAR and may declare `_meta.matchPackages`. If present, the file is only included when
 * at least one classpath JAR contains classes under one of those package prefixes.
 * Files without `matchPackages` are always included.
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

    /**
     * Merges the `reflection` and `resources` sections of every bundled per-library
     * metadata file whose `_meta.matchPackages` match [runtimeClasspath] into
     * `reachability-metadata.json` in [outputDir]. GUI-only files are skipped when
     * [headless] is set.
     */
    @TaskAction
    fun filter() {
        filterLibraryMetadata(
            classpathFiles = runtimeClasspath.files,
            targetJavaVersion = targetJavaVersion.get(),
            headless = headless.get(),
            outputDir = outputDir.get().asFile,
            logger = logger.asNucleusLogger(),
            classLoader = javaClass.classLoader,
        )
    }
}
