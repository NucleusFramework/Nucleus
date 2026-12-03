/*
 * Copyright 2020-2021 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.internal.NucleusProperties
import dev.nucleusframework.desktop.application.internal.asCoreExec
import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.internal.utils.clearDirs
import dev.nucleusframework.internal.utils.delete
import dev.nucleusframework.internal.utils.ioFile
import dev.nucleusframework.internal.utils.notNullProperty
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.SuggestModulesRequest
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.LocalState
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * Runs `jdeps --print-module-deps` over the application classpath via
 * [NucleusPackaging.suggestRuntimeModules] and logs a `modules(...)` DSL line listing the JDK
 * modules it needs beyond the default runtime modules.
 */
@DisableCachingByDefault(because = "Depends on external jdeps tool")
abstract class AbstractSuggestModulesTask : AbstractNucleusTask() {
    @get:Input
    val javaHome: Property<String> =
        objects.notNullProperty<String>().apply {
            set(providers.systemProperty("java.home"))
        }

    @get:InputFiles
    @get:Classpath
    val files: ConfigurableFileCollection = objects.fileCollection()

    @get:InputFile
    @get:PathSensitive(PathSensitivity.ABSOLUTE)
    val launcherMainJar: RegularFileProperty = objects.fileProperty()

    @get:Input
    val modules: ListProperty<String> = objects.listProperty(String::class.java)

    @get:Input
    val jvmTarget: Property<String> = objects.notNullProperty(MIN_JAVA_RUNTIME_VERSION.toString())

    @get:LocalState
    protected val workingDir: Provider<Directory> = project.layout.buildDirectory.dir("compose/tmp/$name")

    /** Runs `jdeps` and logs the suggested runtime modules. */
    @TaskAction
    fun run() {
        fileOperations.clearDirs(workingDir)
        try {
            val suggestedModules =
                NucleusPackaging.suggestRuntimeModules(
                    request =
                        SuggestModulesRequest(
                            javaHome = File(javaHome.get()),
                            jdkFeatureVersion = jvmTarget.get().toIntOrNull() ?: MIN_JAVA_RUNTIME_VERSION,
                            jars = files.files.toList(),
                            mainJar = launcherMainJar.ioFile,
                            excludeDefaultModules = true,
                        ),
                    services = logger.asPackagingServices(processExecutor = execOperations.asCoreExec()),
                )
            val suggestion = "modules(${suggestedModules.joinToString(", ") { "\"$it\"" }})"
            logger.quiet("Suggested runtime modules to include:")
            logger.quiet(suggestion)
        } finally {
            if (!NucleusProperties.preserveWorkingDir(providers).get()) {
                fileOperations.delete(workingDir)
            }
        }
    }
}
