package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.GraalvmStaticMetadataRequest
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
import org.gradle.jvm.toolchain.JavaLauncher

/**
 * Gradle task wrapper delegating static ASM bytecode reachability analysis to
 * [NucleusPackaging.analyzeGraalvmStaticMetadata].
 */
@CacheableTask
abstract class AnalyzeStaticMetadataTask : DefaultTask() {
    /** The runtime classpath JARs (and class directories) to analyze. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val runtimeClasspath: ConfigurableFileCollection

    /**
     * The project's own compiled class directories (e.g. `build/classes/kotlin/main`).
     * Must not include dependency JARs. May overlap with [runtimeClasspath].
     */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val projectClassDirs: ConfigurableFileCollection

    /** Registers a public no-arg `<init>` for unreferenced project classes (#441). */
    @get:Input
    abstract val detectOrphanProjectClasses: Property<Boolean>

    /** Registers a public no-arg `<init>` for every project class that has one (#441). */
    @get:Input
    abstract val reflectionForProjectClasses: Property<Boolean>

    /** Feature version of the JDK native-image runs on (see [javaFeatureVersion]). */
    @get:Input
    abstract val targetJavaVersion: Property<Int>

    /** Output directory where `reachability-metadata.json` is written. */
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /** Scans [runtimeClasspath] and writes `reachability-metadata.json` in [outputDir]. */
    @TaskAction
    fun analyze() {
        NucleusPackaging.analyzeGraalvmStaticMetadata(
            request =
                GraalvmStaticMetadataRequest(
                    classpath = runtimeClasspath.files.toList(),
                    projectClassDirs = projectClassDirs.files.toList(),
                    detectOrphanProjectClasses = detectOrphanProjectClasses.getOrElse(true),
                    reflectionForProjectClasses = reflectionForProjectClasses.getOrElse(false),
                    targetJavaVersion = targetJavaVersion.get(),
                    outputDir = outputDir.get().asFile,
                ),
            services = logger.asPackagingServices(),
        )
    }
}

/**
 * Feature version of the JDK behind [launcher]. For the auto-provisioned GraalVM this comes from
 * the installation's own `release` file, so it follows `toolchain { version / channel }`, a
 * `GRAALVM_HOME` override and the Liberica NIK fallback rather than `graalvm.javaLanguageVersion`.
 */
internal fun javaFeatureVersion(launcher: JavaLauncher): Int = launcher.metadata.languageVersion.asInt()
