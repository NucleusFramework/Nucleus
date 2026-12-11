/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.internal.utils.OS
import dev.nucleusframework.internal.utils.currentOS
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.TargetArch
import dev.nucleusframework.packaging.TargetOs
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Stages layered `appResourcesRootDir` subdirectories (`common/`, `<os>/`, `<os>-<arch>/`) via
 * [NucleusPackaging.stageAppResources], along with any extra staged resource directories
 * (e.g. extracted sandbox native libraries and manifest).
 */
@DisableCachingByDefault(because = "Staging application resource files")
abstract class AbstractPrepareAppResourcesTask : AbstractNucleusTask() {
    @get:Internal
    abstract val appResourcesRootDir: DirectoryProperty

    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val resourceLayerFiles: ConfigurableFileCollection = objects.fileCollection()

    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val extraDirs: ConfigurableFileCollection = objects.fileCollection()

    @get:Input
    abstract val targetArchId: Property<String>

    @get:OutputDirectory
    abstract val destinationDir: DirectoryProperty

    /** Stages the configured layered resources and extra directories into [destinationDir]. */
    @TaskAction
    fun prepare() {
        val outDir = destinationDir.get().asFile
        outDir.deleteRecursively()
        outDir.mkdirs()

        val rootDir = appResourcesRootDir.orNull?.asFile
        if (rootDir != null && rootDir.isDirectory) {
            val targetOs =
                when (currentOS) {
                    OS.Linux -> TargetOs.Linux
                    OS.MacOS -> TargetOs.MacOS
                    OS.Windows -> TargetOs.Windows
                }
            val targetArch =
                when (targetArchId.get()) {
                    "arm64" -> TargetArch.Arm64
                    else -> TargetArch.X64
                }
            NucleusPackaging.stageAppResources(
                sourceDir = rootDir,
                targetDir = outDir,
                targetOs = targetOs,
                targetArch = targetArch,
                layeredOnly = true,
            )
        }

        for (dir in extraDirs.files) {
            if (dir.isDirectory) {
                dir.copyRecursively(outDir, overwrite = true)
            }
        }
    }
}
