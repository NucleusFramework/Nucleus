/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.internal.ConsumerProguardRules
import dev.nucleusframework.desktop.application.internal.ExternalToolRunner
import dev.nucleusframework.desktop.application.internal.asCoreExec
import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.internal.utils.ioFile
import dev.nucleusframework.internal.utils.notNullProperty
import dev.nucleusframework.internal.utils.nullableProperty
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.ProguardConfig
import dev.nucleusframework.packaging.ProguardStepRequest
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
 * Shrinks, optimizes and obfuscates the application JARs with ProGuard by delegating execution to
 * [NucleusPackaging.runProguard].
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

    /** Writes the ProGuard configuration and runs ProGuard into [destinationDir]. */
    @TaskAction
    fun execute() {
        NucleusPackaging.runProguard(
            request =
                ProguardStepRequest(
                    jars = inputFiles.files.toList(),
                    mainJar = mainJar.ioFile,
                    mainClass = mainClass.get(),
                    config =
                        ProguardConfig(
                            version = proguardVersion.get(),
                            isEnabled = true,
                            optimize = dontoptimize.orNull != true,
                            obfuscate = dontobfuscate.orNull != true,
                            joinOutputJars = joinOutputJars.orNull == true,
                            maxHeapSize = maxHeapSize.orNull,
                            consumerRules = consumerRules.get(),
                            consumerRulesExclusions = consumerRulesExclusions.get().toList(),
                        ),
                    javaHome = File(javaHome.get()),
                    proguardClasspath = proguardFiles.files.toList(),
                    destinationDir = destinationDir.ioFile,
                    workingDir = workingDir.ioFile,
                    destinationMainJar = mainJarInDestinationDir.ioFile,
                    defaultComposeRulesFile = defaultComposeRulesFile.orNull?.asFile,
                    includeDefaultRules = false,
                    includeObfuscationSafetyRules = false,
                    additionalConfigurationFiles = configurationFiles.files.toList(),
                    artifactCoordinates = artifactCoordinates.get(),
                    matchExclusionsByJarName = false,
                    verbose = verbose.get(),
                    useAtArgFile = false,
                    preserveMainJarCanonically = false,
                ),
            services =
                logger.asPackagingServices(
                    processExecutor = runExternalTool.asCoreExec(ExternalToolRunner.LogToConsole.Always),
                ),
        )
    }
}
