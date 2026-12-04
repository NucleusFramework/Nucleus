/*
 * Copyright 2020-2021 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.internal.JvmRuntimeProperties
import dev.nucleusframework.desktop.application.internal.asCoreExec
import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.internal.utils.ioFile
import dev.nucleusframework.internal.utils.notNullProperty
import dev.nucleusframework.packaging.DistributionsConfig
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.PackagingConfig
import dev.nucleusframework.packaging.ProcessExecutor
import dev.nucleusframework.packaging.RuntimeImageRequest
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * Builds the application's Java runtime image via [NucleusPackaging.createRuntimeImage] (`jlink`),
 * from either [modules] or, with [includeAllModules], every module of the packaging JDK (except
 * `jdk.jlink`).
 */
@DisableCachingByDefault(because = "Depends on external jlink tool")
@Suppress("UnnecessaryAbstractClass")
abstract class AbstractJLinkTask : AbstractNucleusTask() {
    @get:OutputDirectory
    val destinationDir: DirectoryProperty = objects.directoryProperty()

    @get:Input
    @get:Optional
    val freeArgs: ListProperty<String> = objects.listProperty(String::class.java)

    @get:Internal
    val javaHome: Property<String> =
        objects.notNullProperty<String>().apply {
            set(providers.systemProperty("java.home"))
        }

    @get:Input
    val modules: ListProperty<String> = objects.listProperty(String::class.java)

    @get:Input
    val includeAllModules: Property<Boolean> = objects.notNullProperty()

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    val javaRuntimePropertiesFile: RegularFileProperty = objects.fileProperty()

    /** When true, `jlink` drops `java.desktop`'s `lib/fonts` from the runtime image. */
    @get:Input
    val stripJreFonts: Property<Boolean> = objects.notNullProperty(true)

    @get:Input
    internal val stripDebug: Property<Boolean> = objects.notNullProperty(true)

    @get:Input
    internal val noHeaderFiles: Property<Boolean> = objects.notNullProperty(true)

    @get:Input
    internal val noManPages: Property<Boolean> = objects.notNullProperty(true)

    @get:Input
    internal val stripNativeCommands: Property<Boolean> = objects.notNullProperty(true)

    /** Runs `jlink` to create the custom runtime image in [destinationDir]. */
    @TaskAction
    fun run() {
        execute(execOperations.asCoreExec())
    }

    internal fun execute(processExecutor: ProcessExecutor) {
        val runtimeProps =
            if (includeAllModules.get() || javaRuntimePropertiesFile.isPresent) {
                JvmRuntimeProperties.readFromFile(javaRuntimePropertiesFile.ioFile)
            } else {
                null
            }
        val config =
            PackagingConfig(
                nativeDistributions =
                    DistributionsConfig(
                        modules = modules.get(),
                        includeAllModules = includeAllModules.get(),
                        stripJreFonts = stripJreFonts.get(),
                    ),
            )
        NucleusPackaging.createRuntimeImage(
            config = config,
            request =
                RuntimeImageRequest(
                    javaHome = File(javaHome.get()),
                    outputDir = destinationDir.ioFile,
                    jdkFeatureVersion = runtimeProps?.majorVersion ?: MIN_JAVA_RUNTIME_VERSION,
                    availableModules = runtimeProps?.availableModules.orEmpty(),
                    stripDebug = stripDebug.get(),
                    noHeaderFiles = noHeaderFiles.get(),
                    noManPages = noManPages.get(),
                    stripNativeCommands = stripNativeCommands.get(),
                    compressionArg = null,
                    importTrustedCertificates = false,
                    useDefaultCompression = false,
                    extraArgs = freeArgs.orNull.orEmpty(),
                ),
            services = logger.asPackagingServices(processExecutor = processExecutor),
        )
    }
}
