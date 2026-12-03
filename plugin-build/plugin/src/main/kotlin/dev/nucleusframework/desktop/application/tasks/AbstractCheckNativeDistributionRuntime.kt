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
import dev.nucleusframework.packaging.CheckRuntimeRequest
import dev.nucleusframework.packaging.NucleusPackaging
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

// __COMPOSE_NATIVE_DISTRIBUTIONS_MIN_JAVA_VERSION__
internal const val MIN_JAVA_RUNTIME_VERSION = 17

/**
 * Probes the JDK at [jdkHome] used for packaging via [NucleusPackaging.checkRuntime] and writes
 * its major version and module list to [javaRuntimePropertiesFile].
 */
@CacheableTask
abstract class AbstractCheckNativeDistributionRuntime : AbstractNucleusTask() {
    @get:Classpath
    val jdkVersionProbeJar: ConfigurableFileCollection = objects.fileCollection()

    @get:PathSensitive(PathSensitivity.ABSOLUTE)
    @get:InputDirectory
    val jdkHome: Property<String> = objects.notNullProperty()

    @get:Input
    abstract val checkJdkVendor: Property<Boolean>

    private val taskDir = project.layout.buildDirectory.dir("compose/tmp/$name")

    @get:OutputFile
    val javaRuntimePropertiesFile: Provider<RegularFile> = taskDir.map { it.file("properties.bin") }

    /** Runs the JDK probe and writes the resulting [JvmRuntimeProperties]. */
    @TaskAction
    fun run() {
        taskDir.ioFile.mkdirs()

        val info =
            NucleusPackaging.checkRuntime(
                request =
                    CheckRuntimeRequest(
                        javaHome = File(jdkHome.orNull ?: error("Missing jdkHome value")),
                        checkJdkVendor = checkJdkVendor.get(),
                        requirePackagingTools = true,
                    ),
                services = logger.asPackagingServices(processExecutor = execOperations.asCoreExec()),
            )
        JvmRuntimeProperties.writeToFile(
            JvmRuntimeProperties(info.featureVersion, info.availableModules),
            javaRuntimePropertiesFile.ioFile,
        )
    }
}
