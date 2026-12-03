/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.internal.ConsumerProguardRules
import dev.nucleusframework.desktop.application.internal.CoreProguard
import dev.nucleusframework.desktop.application.internal.ExternalToolRunner
import dev.nucleusframework.desktop.application.internal.asCoreExec
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.internal.utils.clearDirs
import dev.nucleusframework.internal.utils.ioFile
import dev.nucleusframework.internal.utils.jvmToolFile
import dev.nucleusframework.internal.utils.notNullProperty
import dev.nucleusframework.internal.utils.nullableProperty
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.LocalState
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * Shrinks, optimizes and obfuscates the application JARs with ProGuard: every input JAR is mapped to an output
 * JAR in [destinationDir] (or joined into the main JAR with [joinOutputJars]), non-JAR inputs are copied as is,
 * and ProGuard runs on a generated root configuration that keeps [mainClass]'s `main` and includes the default
 * Compose rules, the consumer rules of the input JARs ([consumerRules]) and [configurationFiles].
 */
@DisableCachingByDefault(because = "Depends on external ProGuard tool")
abstract class AbstractProguardTask : AbstractNucleusTask() {
    @get:InputFiles
    @get:Classpath
    val inputFiles: ConfigurableFileCollection = objects.fileCollection()

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    val mainJar: RegularFileProperty = objects.fileProperty()

    @get:Internal
    val mainJarBaseName: Property<String> = objects.property(String::class.java)

    @get:Internal
    internal val mainJarInDestinationDir: Provider<RegularFile>
        get() = destinationDir.file(mainJarBaseName)

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    val configurationFiles: ConfigurableFileCollection = objects.fileCollection()

    @get:Optional
    @get:Input
    val dontobfuscate: Property<Boolean> = objects.nullableProperty()

    @get:Optional
    @get:Input
    val dontoptimize: Property<Boolean> = objects.nullableProperty()

    @get:Optional
    @get:Input
    val joinOutputJars: Property<Boolean> = objects.nullableProperty()

    // todo: DSL for excluding default rules
    @get:Optional
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    val defaultComposeRulesFile: RegularFileProperty = objects.fileProperty()

    /** Apply the keep rules the input JARs ship under `META-INF/proguard/` ([ConsumerProguardRules]). */
    @get:Input
    val consumerRules: Property<Boolean> = objects.notNullProperty(false)

    /** Dependencies whose embedded rules are left out: `group:module` or a project path, `*` wildcards. */
    @get:Input
    val consumerRulesExclusions: SetProperty<String> = objects.setProperty(String::class.java)

    /**
     * `group:module` (or project path) of each input JAR, keyed by absolute path, to match
     * [consumerRulesExclusions]. Derived from [inputFiles], so not an input of its own.
     */
    @get:Internal
    val artifactCoordinates: MapProperty<String, String> = objects.mapProperty(String::class.java, String::class.java)

    @get:Input
    val proguardVersion: Property<String> = objects.notNullProperty()

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    val proguardFiles: ConfigurableFileCollection = objects.fileCollection()

    @get:Input
    val javaHome: Property<String> = objects.notNullProperty(System.getProperty("java.home"))

    @get:Input
    val mainClass: Property<String> = objects.notNullProperty()

    @get:Internal
    val maxHeapSize: Property<String> = objects.nullableProperty()

    @get:OutputDirectory
    val destinationDir: DirectoryProperty = objects.directoryProperty()

    @get:LocalState
    protected val workingDir: Provider<Directory> = project.layout.buildDirectory.dir("compose/tmp/$name")

    private val rootConfigurationFile = workingDir.map { it.file("root-config.pro") }

    private val jarsConfigurationFile = workingDir.map { it.file("jars-config.pro") }

    private val consumerRulesDir = workingDir.map { it.dir("consumer-rules") }

    private val flattenedMrJarsDir = workingDir.map { it.dir("mr-jars") }

    /** Writes the ProGuard configuration and runs ProGuard into [destinationDir]. */
    @TaskAction
    fun execute() {
        val javaHomeDir = File(javaHome.get())

        fileOperations.clearDirs(destinationDir, workingDir)
        val destination = destinationDir.ioFile.absoluteFile
        val libraryJarsConfig =
            CoreProguard.resolveLibraryJarsConfig(
                javaHome = javaHomeDir,
                modulesExtractDir = workingDir.ioFile.resolve("jdk-modules"),
                exec = execOperations.asCoreExec(),
            )

        val join = joinOutputJars.orNull == true
        val destMainJar = mainJarInDestinationDir.ioFile
        val jarPlan =
            CoreProguard.planJarMappings(
                inputFiles = inputFiles,
                mainJar = mainJar.ioFile,
                destinationMainJar = destMainJar,
                destinationDir = destination,
                joinOutputJars = join,
            )

        CoreProguard.writeJarsConfig(
            file = jarsConfigurationFile.ioFile,
            plan = jarPlan,
            destinationMainJar = destMainJar,
            joinOutputJars = join,
            libraryJarsConfig = libraryJarsConfig,
        )

        val includeFiles =
            buildList {
                add(jarsConfigurationFile.ioFile)
                defaultComposeRulesFile.orNull?.asFile?.let(::add)
                addAll(extractConsumerRules(jarPlan.inputToOutputJars.keys.toList()))
                addAll(configurationFiles.files)
            }
        CoreProguard.writeRootConfig(
            file = rootConfigurationFile.ioFile,
            mainClass = mainClass.get(),
            dontObfuscate = dontobfuscate.orNull == true,
            dontOptimize = dontoptimize.orNull == true,
            includeFiles = includeFiles,
        )

        val javaBinary = jvmToolFile(toolName = "java", javaHome = javaHomeDir)
        val args =
            CoreProguard.buildJvmArgs(
                maxHeapSize = maxHeapSize.orNull,
                proguardClasspath = proguardFiles.files.toList(),
                rootConfigFile = rootConfigurationFile.ioFile,
                verbose = verbose.get(),
                useAtArgFile = false,
            )

        runExternalTool(
            tool = javaBinary,
            args = args,
            environment = emptyMap(),
            logToConsole = ExternalToolRunner.LogToConsole.Always,
        ).assertNormalExitValue()
    }

    private data class PreparedProguardInputs(
        val inputToOutputJars: LinkedHashMap<File, File>,
        val extraLibraryJars: List<File>,
        val consumerRuleJars: List<File>,
        val effectiveToOriginalJar: Map<File, File>,
    )

    private fun prepareProguardInputs(
        rawInputToOutputJars: Map<File, File>,
        targetJavaVersion: Int,
    ): PreparedProguardInputs {
        val inputToOutputJars = LinkedHashMap<File, File>()
        val extraLibraryJars = mutableListOf<File>()
        val consumerRuleJars = mutableListOf<File>()
        val effectiveToOriginalJar = HashMap<File, File>()
        val mrJarsDir = flattenedMrJarsDir.ioFile
        val mainJarFile = mainJar.ioFile

        for ((originalInput, outputJar) in rawInputToOutputJars) {
            val flattenedTarget = mrJarsDir.resolve(originalInput.mangledName())
            val result =
                MultiReleaseJarFlattener.prepareForProguard(
                    originalInput,
                    flattenedTarget,
                    targetJavaVersion,
                )
            when (result) {
                MultiReleaseFlattenResult.NotApplicable -> {
                    inputToOutputJars[originalInput] = outputJar
                    consumerRuleJars += originalInput
                    effectiveToOriginalJar[originalInput] = originalInput
                }

                is MultiReleaseFlattenResult.Flattened -> {
                    logger.info("Flattened multi-release JAR '${originalInput.name}' for JDK $targetJavaVersion")
                    inputToOutputJars[result.output] = outputJar
                    consumerRuleJars += result.output
                    effectiveToOriginalJar[result.output] = originalInput
                }

                is MultiReleaseFlattenResult.SignedMultiRelease -> {
                    check(originalInput != mainJarFile) {
                        "Cannot flatten signed multi-release main JAR '${originalInput.name}' for ProGuard."
                    }
                    logger.warn(
                        "w: Signed multi-release JAR '${originalInput.name}' was copied unchanged and passed " +
                            "to ProGuard as -libraryjars to preserve its signature.",
                    )
                    originalInput.copyTo(outputJar, overwrite = true)
                    extraLibraryJars += result.libraryView
                    consumerRuleJars += result.libraryView
                    effectiveToOriginalJar[result.libraryView] = originalInput
                }
            }
        }
        return PreparedProguardInputs(inputToOutputJars, extraLibraryJars, consumerRuleJars, effectiveToOriginalJar)
    }

    private fun resolveTargetJavaVersion(javaHome: File): Int {
        jdkFeatureVersion(javaHome)?.let { return it }
        val currentJavaHome = File(System.getProperty("java.home"))
        if (javaHome.canonicalFile == currentJavaHome.canonicalFile) {
            return Runtime.version().feature()
        }
        error(
            "Cannot determine Java feature version for '$javaHome' (missing or unparsable 'release' file). " +
                "Point the application's javaHome at a JDK.",
        )
    }

    private fun extractConsumerRules(
        jars: List<File>,
        effectiveToOriginalJar: Map<File, File>,
    ): Sequence<File> {
        if (!consumerRules.get()) return emptySequence()
        val exclusions = consumerRulesExclusions.get()
        val coordinates = artifactCoordinates.get()
        if (exclusions.isNotEmpty() && coordinates.isEmpty()) {
            logger.warn(
                "w: proguard.consumerRulesExclusions ignored: no Gradle coordinates are known for the input " +
                    "JARs, so none can be matched (a fromFiles application, or no external dependency).",
            )
        }
        val matched = HashSet<String>()
        val result =
            ConsumerProguardRules.extract(jars, consumerRulesDir.ioFile) { jar ->
                val original = effectiveToOriginalJar[jar] ?: jar
                val coordinate = coordinates[original.absoluteFile.normalize().path]
                val hits = ConsumerProguardRules.matchingExclusions(coordinate, exclusions)
                matched += hits
                hits.isNotEmpty()
            }
        if (coordinates.isNotEmpty()) {
            for (pattern in exclusions - matched) {
                logger.warn("w: proguard.consumerRulesExclusions: '$pattern' matches no input JAR.")
            }
        }
        for (skipped in result.skipped) {
            logger.warn(
                "w: ProGuard rules '${skipped.entry}' of '${skipped.jar.name}' not applied (${skipped.reason}). " +
                    "Add the rules you need to proguard.configurationFiles.",
            )
        }
        logger.info("Applying ${result.files.size} ProGuard rule file(s) embedded in the input JARs")
        return result.files.asSequence()
    }
}
