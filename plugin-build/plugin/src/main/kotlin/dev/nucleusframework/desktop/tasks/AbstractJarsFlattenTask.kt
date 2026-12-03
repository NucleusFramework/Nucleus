/*
 * Copyright 2020-2024 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.tasks

import dev.nucleusframework.desktop.application.internal.files.CoreJarFlattenOptions
import dev.nucleusframework.desktop.application.internal.files.CoreJarFlattener
import dev.nucleusframework.desktop.application.internal.files.isJarFile
import dev.nucleusframework.internal.utils.delete
import dev.nucleusframework.internal.utils.ioFile
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.Classpath
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * This task flattens all jars from the input directory into the single one,
 * which is used later as a single source for uberjar.
 *
 * This task is necessary because the standard Jar/Zip task evaluates own `from()` args eagerly
 * [in the configuration phase](https://discuss.gradle.org/t/why-is-the-closure-in-from-method-of-copy-task-evaluated-in-config-phase/23469/4)
 * and snapshots an empty list of files in the Proguard destination directory,
 * instead of a list of real jars after Proguard task execution.
 *
 * Also, we use output to the single jar instead of flattening to the directory in the filesystem because:
 * - Windows filesystem is case-insensitive and not every jar can be unzipped without losing files
 * - it's just faster
 */
@DisableCachingByDefault(because = "Flattens JARs into a single uber JAR; fast and not worth caching")
abstract class AbstractJarsFlattenTask : AbstractNucleusTask() {
    @get:InputFiles
    @get:Classpath
    val inputFiles: ConfigurableFileCollection = objects.fileCollection()

    @get:OutputFile
    val flattenedJar: RegularFileProperty = objects.fileProperty()

    /** Writes every input JAR's entries (and plain input files) into [flattenedJar], merging service files. */
    @TaskAction
    fun execute() {
        fileOperations.delete(flattenedJar)

        val jars = mutableListOf<File>()
        val plainFiles = mutableListOf<File>()
        inputFiles.asFileTree.visit {
            if (!it.isDirectory) {
                if (it.file.isJarFile) jars += it.file else plainFiles += it.file
            }
        }

        CoreJarFlattener.flatten(
            jars = jars,
            outputJar = flattenedJar.ioFile,
            plainFiles = plainFiles,
            options =
                CoreJarFlattenOptions(
                    preserveManifest = true,
                    deduplicateServices = false,
                    preserveTimestamps = true,
                ),
        )
    }
}
