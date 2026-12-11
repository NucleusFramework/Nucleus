/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.internal.asCoreExec
import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.internal.utils.ioFile
import dev.nucleusframework.internal.utils.ioFileOrNull
import dev.nucleusframework.internal.utils.notNullProperty
import dev.nucleusframework.internal.utils.nullableProperty
import dev.nucleusframework.packaging.NativeMacAppDirRequest
import dev.nucleusframework.packaging.NucleusPackaging
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * Assembles a macOS `.app` bundle around a native [executable] via
 * [NucleusPackaging.createNativeMacAppDir].
 */
@DisableCachingByDefault(because = "Depends on external macOS native tools")
@Suppress("UnnecessaryAbstractClass")
abstract class AbstractNativeMacApplicationPackageAppDirTask : AbstractNativeMacApplicationPackageTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.ABSOLUTE)
    val executable: RegularFileProperty = objects.fileProperty()

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.ABSOLUTE)
    val iconFile: RegularFileProperty = objects.fileProperty()

    @get:Input
    val bundleID: Property<String> = objects.notNullProperty<String>().value(packageName)

    @get:Input
    @get:Optional
    val appCategory: Property<String> = objects.nullableProperty()

    @get:Input
    @get:Optional
    val copyright: Property<String> = objects.nullableProperty()

    @get:Input
    @get:Optional
    val minimumSystemVersion: Property<String> = objects.nullableProperty()

    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.ABSOLUTE)
    val composeResourcesDirs: ConfigurableFileCollection = objects.fileCollection()

    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    internal val macLayeredIcons: DirectoryProperty = objects.directoryProperty()

    override fun createPackage(
        destinationDir: File,
        workingDir: File,
    ) {
        NucleusPackaging.createNativeMacAppDir(
            request =
                NativeMacAppDirRequest(
                    executable = executable.ioFile,
                    packageName = packageName.get(),
                    bundleName = bundleName.get(),
                    packageVersion = packageVersion.get(),
                    bundleId = bundleID.get(),
                    iconFile = iconFile.ioFileOrNull,
                    layeredIconsDir = macLayeredIcons.ioFileOrNull,
                    appCategory = appCategory.orNull,
                    copyright = copyright.orNull,
                    minimumSystemVersion = minimumSystemVersion.orNull,
                    composeResourcesDirs = composeResourcesDirs.files.toList(),
                    destinationDir = destinationDir,
                    workingDir = workingDir,
                ),
            services = logger.asPackagingServices(runExternalTool.asCoreExec()),
        )
    }
}
