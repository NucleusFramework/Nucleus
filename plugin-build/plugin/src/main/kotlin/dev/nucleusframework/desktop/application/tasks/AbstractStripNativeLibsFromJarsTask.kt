/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.SandboxJarsRequest
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Strips native libraries from dependency JARs when sandboxing is enabled and rewrites the
 * extract-and-load call sites that would otherwise break in store distributions (issue #317),
 * delegating the actual JAR rewriting and manifest generation to
 * [NucleusPackaging.prepareSandboxedJars].
 */
@DisableCachingByDefault(because = "Rewrites JARs to strip native libs; fast and not worth caching")
abstract class AbstractStripNativeLibsFromJarsTask : AbstractNucleusTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val inputJars: ConfigurableFileCollection

    @get:Input
    abstract val mainJarName: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /** Receives `nucleus-sandbox-manifest.properties` (`sha256(marker or original lib)=bundledLibName`). */
    @get:OutputDirectory
    abstract val manifestOutputDir: DirectoryProperty

    /**
     * Substrings matched against input JAR simple names. A JAR whose name contains any entry here
     * is copied verbatim (native libs kept, classes not rewritten) — escape hatch for loaders that
     * validate extracted content and would reject a marker.
     */
    @get:Input
    abstract val keepNativeLibsInJar: SetProperty<String>

    @get:Internal
    val mainJarInOutputDir: Provider<RegularFile>
        get() =
            outputDir.map { dir ->
                val metaFile = dir.asFile.resolve(MAIN_JAR_META_FILE)
                val mangledName = if (metaFile.exists()) metaFile.readText().trim() else mainJarName.get()
                dir.file(mangledName)
            }

    /** Rewrites every input JAR into [outputDir] and writes the marker manifest into [manifestOutputDir]. */
    @TaskAction
    fun strip() {
        NucleusPackaging.prepareSandboxedJars(
            request =
                SandboxJarsRequest(
                    jars = inputJars.files.toList(),
                    mainJarName = mainJarName.get(),
                    outputDir = outputDir.get().asFile,
                    manifestOutputDir = manifestOutputDir.get().asFile,
                    extractNativesDir = null,
                    keepNativeLibsInJar = keepNativeLibsInJar.get().toList(),
                    stripSignatures = false,
                    writeClasspathMetadata = true,
                ),
            services = logger.asPackagingServices(),
        )
    }

    private companion object {
        const val MAIN_JAR_META_FILE = ".main-jar-name"
    }
}
