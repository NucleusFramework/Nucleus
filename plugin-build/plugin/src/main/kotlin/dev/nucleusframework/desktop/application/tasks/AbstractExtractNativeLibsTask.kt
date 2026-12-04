/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.TargetArch
import dev.nucleusframework.packaging.TargetOs
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Extracts native libraries from dependency JARs and places them in an output directory
 * so they can be included in app resources (and signed automatically by the packaging plugin).
 *
 * This is required for macOS App Sandbox compatibility: sandboxed apps cannot load
 * unsigned native code extracted to temp directories at runtime.
 */
@DisableCachingByDefault(because = "Extracts native libs from JARs; output depends on JAR content order")
abstract class AbstractExtractNativeLibsTask : AbstractNucleusTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val inputJars: ConfigurableFileCollection

    @get:Input
    abstract val targetOs: Property<String>

    @get:Input
    abstract val targetArch: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /** Clears [outputDir] and extracts into it every native library of [inputJars] built for the target OS/arch. */
    @TaskAction
    fun extract() {
        val outDir = outputDir.get().asFile
        val expectedOs = TargetOs.entries.firstOrNull { it.id == targetOs.get() }
        val expectedArch = TargetArch.entries.firstOrNull { it.id == targetArch.get() }
        if (expectedOs == null || expectedArch == null) {
            if (outDir.exists()) outDir.deleteRecursively()
            outDir.mkdirs()
            return
        }
        NucleusPackaging.extractNativeLibs(
            jars = inputJars.files.toList(),
            outputDir = outDir,
            targetOs = expectedOs,
            targetArch = expectedArch,
            services = logger.asPackagingServices(),
        )
    }
}
