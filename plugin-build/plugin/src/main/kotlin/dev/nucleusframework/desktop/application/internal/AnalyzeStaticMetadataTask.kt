package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.desktop.application.internal.analyzer.BytecodeAnalyzer
import dev.nucleusframework.desktop.application.internal.analyzer.ReflectionEntry
import dev.nucleusframework.desktop.application.internal.analyzer.buildReachabilityMetadataJson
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
import java.io.File

/**
 * Statically analyzes bytecode in all runtime classpath JARs and generates
 * GraalVM reachability metadata (reflection, JNI, resources) that can be
 * detected without running the application.
 *
 * The output directory contains a `reachability-metadata.json` file in the
 * standard GraalVM format, ready to be passed as `-H:ConfigurationFileDirectories=`.
 *
 * Orphan / project-class detection (#441) is performed inside
 * [BytecodeAnalyzer.analyzeClasspath] in the same classpath walk as the other detectors.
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

    /**
     * When true (default), register a public no-arg `<init>` for project classes that no
     * bytecode references — the generic fix for Room `_Impl` and friends. See #441.
     */
    @get:Input
    abstract val detectOrphanProjectClasses: Property<Boolean>

    /**
     * When true, register a public no-arg `<init>` for every project class that has one.
     * Opt-in sledgehammer; implies a larger image. Supersedes the orphan rule when both
     * are enabled (superset). See #441.
     */
    @get:Input
    abstract val reflectionForProjectClasses: Property<Boolean>

    /**
     * Feature version of the JDK native-image runs on, read from the resolved GraalVM toolchain
     * (see [javaFeatureVersion]). Multi-release JARs are analyzed as that JDK reads them.
     */
    @get:Input
    abstract val targetJavaVersion: Property<Int>

    /** Output directory where reachability-metadata.json is written. */
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /**
     * Scans [runtimeClasspath] and writes the detected reflection, JNI and resource
     * metadata to `reachability-metadata.json` in [outputDir] (an empty `{}` when there
     * is nothing to analyze).
     */
    @TaskAction
    fun analyze() {
        val outDir = outputDir.get().asFile
        outDir.mkdirs()

        val classpathEntries = runtimeClasspath.files.filter { it.exists() }
        val jars = classpathEntries.filter { it.name.endsWith(".jar") }
        val classDirs = classpathEntries.filter { it.isDirectory }
        if (jars.isEmpty() && classDirs.isEmpty()) {
            logger.info("No JARs or class directories to analyze for static metadata")
            File(outDir, "reachability-metadata.json").writeText("{}\n")
            return
        }

        logger.lifecycle(
            "Static bytecode analysis: scanning ${jars.size} JARs" +
                if (classDirs.isNotEmpty()) " + ${classDirs.size} class directories" else "",
        )

        val orphanEnabled = detectOrphanProjectClasses.getOrElse(true)
        val allProjectEnabled = reflectionForProjectClasses.getOrElse(false)
        val projectDirs = projectClassDirs.files.filter { it.isDirectory && it.exists() }

        val result =
            BytecodeAnalyzer.analyzeClasspath(
                files = classpathEntries,
                projectClassDirs = projectDirs,
                detectOrphanProjectClasses = orphanEnabled,
                reflectionForProjectClasses = allProjectEnabled,
                targetJavaVersion = targetJavaVersion.get(),
            )

        val projectEntries = result.projectClassEntries
        if (orphanEnabled || allProjectEnabled) {
            val tag = if (allProjectEnabled) "project-class" else "orphan"
            logProjectEntries(tag, projectEntries)
        }

        val allReflection = result.allReflectionEntries
        val jniEntries = result.jniEntries
        val resources = result.resourcePatterns

        logger.lifecycle(
            "Static analysis found: " +
                "${allReflection.size} reflection, " +
                "${jniEntries.size} JNI, " +
                "${resources.size} resource entries" +
                if (projectEntries.isNotEmpty()) {
                    " (${projectEntries.size} from project-class detector)"
                } else {
                    ""
                },
        )

        val json = buildReachabilityMetadataJson(allReflection, jniEntries, resources)
        File(outDir, "reachability-metadata.json").writeText(json)

        logger.lifecycle("Static metadata written to: $outDir")
    }

    private fun logProjectEntries(
        tag: String,
        entries: Set<ReflectionEntry>,
    ) {
        logger.lifecycle(
            "Project-class detector ($tag): ${entries.size} entr" +
                if (entries.size == 1) "y" else "ies",
        )
        val limit = if (tag == "project-class") MAX_LOGGED_PROJECT_CLASSES else Int.MAX_VALUE
        val sorted = entries.sortedBy { it.type }
        for (entry in sorted.take(limit)) {
            logger.lifecycle("[$tag] ${entry.type}")
        }
        if (sorted.size > limit) {
            logger.lifecycle("[$tag] … and ${sorted.size - limit} more")
        }
    }
}

/** Number of project classes listed in the log by the `reflectionForProjectClasses` path. */
private const val MAX_LOGGED_PROJECT_CLASSES = 50

/**
 * Feature version of the JDK behind [launcher]. For the auto-provisioned GraalVM this comes from
 * the installation's own `release` file, so it follows `toolchain { version / channel }`, a
 * `GRAALVM_HOME` override and the Liberica NIK fallback rather than `graalvm.javaLanguageVersion`.
 */
internal fun javaFeatureVersion(launcher: JavaLauncher): Int = launcher.metadata.languageVersion.asInt()
