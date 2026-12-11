/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.internal.asCoreExec
import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.PatchMacJvmRequest
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * Produces a vtool-patched copy of the source JDK's `java` binary with
 * `LC_BUILD_VERSION` set to the given SDK version, enabling Liquid Glass on
 * macOS without requiring a JDK built with Xcode 26. Runs at execution time
 * (not configuration time) so the build is compatible with Gradle's
 * configuration cache.
 */
@DisableCachingByDefault(because = "Output is platform- and JDK-binary-specific; local cache is cheaper than remote")
abstract class AbstractPatchMacJvmTask : AbstractNucleusTask() {
    @get:Input
    abstract val sourceJavaHome: Property<String>

    @get:Input
    abstract val minimumSystemVersion: Property<String>

    @get:Input
    abstract val sdkVersion: Property<String>

    @get:OutputDirectory
    abstract val outputJavaHome: DirectoryProperty

    @get:Internal
    val patchedJavaBinary: Provider<RegularFile>
        get() = outputJavaHome.file("bin/java")

    /** Writes the patched `bin/java` (with `lib` symlinked to the source JDK) into [outputJavaHome]. */
    @TaskAction
    fun patch() {
        NucleusPackaging.patchMacJvm(
            request =
                PatchMacJvmRequest(
                    sourceJavaHome = File(sourceJavaHome.get()),
                    outputJavaHome = outputJavaHome.get().asFile,
                    minimumSystemVersion = minimumSystemVersion.get(),
                    sdkVersion = sdkVersion.get(),
                ),
            services = logger.asPackagingServices(processExecutor = execOperations.asCoreExec()),
        )
    }
}
