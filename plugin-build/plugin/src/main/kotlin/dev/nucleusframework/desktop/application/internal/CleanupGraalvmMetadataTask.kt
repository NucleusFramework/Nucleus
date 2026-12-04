package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.GraalvmMetadataCleanupRequest
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.TargetOs
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * Gradle task wrapper delegating manual `reachability-metadata.json` cleanup and audit to
 * [NucleusPackaging.cleanupGraalvmMetadata].
 */
@DisableCachingByDefault(because = "Modifies user source files in-place")
abstract class CleanupGraalvmMetadataTask : DefaultTask() {
    /** Runtime classpath JARs (for L1 library metadata + native-image.properties + class index). */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val runtimeClasspath: ConfigurableFileCollection

    /** Feature version of the JDK native-image runs on (see [javaFeatureVersion]). */
    @get:Input
    abstract val targetJavaVersion: Property<Int>

    /** File listing Oracle repo metadata directories (output of resolveGraalvmReachabilityMetadata). */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    @get:Optional
    abstract val metadataRepoDirsFile: RegularFileProperty

    /** Static analysis / L1 output directories containing `reachability-metadata.json`. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    @get:Optional
    abstract val staticAnalysisDir: ConfigurableFileCollection

    /** Current platform name (`windows`, `macos`, `linux`) for L3 metadata. */
    @get:Input
    abstract val platformName: Property<String>

    /** Main class name (optional, used to baseline the main entry point). */
    @get:Input
    @get:Optional
    abstract val mainClass: Property<String>

    /** The project's native-image config directory to clean up. */
    @get:Input
    abstract val configDir: Property<File>

    /** Drops unresolvable type entries after the baseline pass when `true`. */
    @get:Input
    abstract val removeUnresolvable: Property<Boolean>

    /** Analyzes without rewriting the config file when `true`. */
    @get:Input
    abstract val dryRun: Property<Boolean>

    /** Package prefixes from `exactReachabilityMetadata` protected from unresolvable pruning. */
    @get:Input
    abstract val exactReachabilityPackages: ListProperty<String>

    /** Cleans and audits the project's `reachability-metadata.json`. */
    @TaskAction
    fun cleanup() {
        val repoDirs =
            metadataRepoDirsFile.orNull
                ?.asFile
                ?.takeIf { it.isFile }
                ?.readLines()
                ?.mapNotNull { line -> line.trim().takeIf { it.isNotEmpty() }?.let(::File) }
                .orEmpty()
        val targetOs =
            when (platformName.get().lowercase()) {
                "windows" -> TargetOs.Windows
                "macos" -> TargetOs.MacOS
                "linux" -> TargetOs.Linux
                else -> TargetOs.current()
            }
        NucleusPackaging.cleanupGraalvmMetadata(
            request =
                GraalvmMetadataCleanupRequest(
                    runtimeClasspath = runtimeClasspath.files.toList(),
                    targetJavaVersion = targetJavaVersion.get(),
                    metadataRepoDirs = repoDirs,
                    staticAnalysisDirs = staticAnalysisDir.files.toList(),
                    targetOs = targetOs,
                    mainClass = mainClass.orNull?.takeIf { it.isNotBlank() },
                    configDir = configDir.get(),
                    removeUnresolvable = removeUnresolvable.getOrElse(false),
                    dryRun = dryRun.getOrElse(false),
                    exactReachabilityPackages = exactReachabilityPackages.getOrElse(emptyList()),
                    removeUnresolvableHint =
                        "pass -P${NucleusProperties.GRAALVM_CLEANUP_REMOVE_UNRESOLVABLE}=true to remove",
                ),
            services = logger.asPackagingServices(),
        )
    }
}
