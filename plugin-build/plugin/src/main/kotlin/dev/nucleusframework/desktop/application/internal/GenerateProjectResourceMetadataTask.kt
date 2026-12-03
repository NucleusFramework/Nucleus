package dev.nucleusframework.desktop.application.internal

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
 * Registers the project's own resources for inclusion in the GraalVM native image.
 *
 * native-image only embeds resources that are explicitly registered; statically we cannot
 * resolve dynamic `getResourceAsStream(path)` calls (paths coming from an index file, a
 * database, user input, …). To match the JVM distribution — where every resource ends up in
 * the uber JAR — this task walks the project's resource source directories (its own source
 * sets plus those of `project(...)` module dependencies) and emits one glob per top-level
 * entry: a directory is registered recursively (e.g. `commands` → all files under it), a file
 * keeps its own name (e.g. `tips.md`).
 *
 * The output is a standard `reachability-metadata.json`, passed to native-image via
 * `-H:ConfigurationFileDirectories=`.
 */
@CacheableTask
abstract class GenerateProjectResourceMetadataTask : DefaultTask() {
    /** The project's resource source directories (already resolved at configuration time). */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val resourceDirs: ConfigurableFileCollection

    /** Output directory where reachability-metadata.json is written. */
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /**
     * Writes `reachability-metadata.json` to [outputDir] with one resource glob per top-level
     * entry of [resourceDirs], skipping hidden entries and `META-INF`.
     */
    @TaskAction
    fun generate() {
        generateProjectResourceMetadata(
            resourceDirs = resourceDirs.files,
            outputDir = outputDir.get().asFile,
            logger = logger.asNucleusLogger(),
        )
    }
}
