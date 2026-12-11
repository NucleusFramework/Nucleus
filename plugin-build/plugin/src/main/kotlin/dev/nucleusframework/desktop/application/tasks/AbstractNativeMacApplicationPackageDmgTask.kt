/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.dsl.DmgContentEntry
import dev.nucleusframework.desktop.application.dsl.DmgFormat
import dev.nucleusframework.desktop.application.internal.ExternalToolRunner
import dev.nucleusframework.desktop.application.internal.asCoreExec
import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.desktop.application.internal.toConfig
import dev.nucleusframework.internal.utils.ioFile
import dev.nucleusframework.internal.utils.notNullProperty
import dev.nucleusframework.packaging.NativeMacDmgRequest
import dev.nucleusframework.packaging.NucleusPackaging
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.work.DisableCachingByDefault
import java.io.File

/**
 * Builds a DMG from the `.app` in [appDir] via [NucleusPackaging.packageNativeMacDmg].
 */
@DisableCachingByDefault(because = "Depends on external macOS native tools")
abstract class AbstractNativeMacApplicationPackageDmgTask : AbstractNativeMacApplicationPackageTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.ABSOLUTE)
    val hdiutil: RegularFileProperty = objects.fileProperty().value { File("/usr/bin/hdiutil") }

    @get:InputFile
    @get:PathSensitive(PathSensitivity.ABSOLUTE)
    val osascript: RegularFileProperty = objects.fileProperty().value { File("/usr/bin/osascript") }

    @get:Input
    val installDir: Property<String> = objects.notNullProperty("/Applications")

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val appDir: DirectoryProperty = objects.directoryProperty()

    @get:Input
    @get:Optional
    val dmgFormat: Property<DmgFormat> = objects.property(DmgFormat::class.java)

    @get:Input
    @get:Optional
    val dmgIconSize: Property<Int> = objects.property(Int::class.java)

    @get:Input
    @get:Optional
    val dmgWindowX: Property<Int> = objects.property(Int::class.java)

    @get:Input
    @get:Optional
    val dmgWindowY: Property<Int> = objects.property(Int::class.java)

    @get:Input
    @get:Optional
    val dmgWindowWidth: Property<Int> = objects.property(Int::class.java)

    @get:Input
    @get:Optional
    val dmgWindowHeight: Property<Int> = objects.property(Int::class.java)

    @get:Input
    @get:Optional
    val dmgTitle: Property<String> = objects.property(String::class.java)

    @get:Input
    @get:Optional
    val dmgBackgroundColor: Property<String> = objects.property(String::class.java)

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.ABSOLUTE)
    val dmgBackgroundImage: RegularFileProperty = objects.fileProperty()

    @get:Input
    val dmgContents: ListProperty<DmgContentEntry> =
        objects.listProperty(DmgContentEntry::class.java).convention(emptyList())

    override fun createPackage(
        destinationDir: File,
        workingDir: File,
    ) {
        val logToConsole = ExternalToolRunner.LogToConsole.OnlyWhenVerbose
        NucleusPackaging.packageNativeMacDmg(
            request =
                NativeMacDmgRequest(
                    appDir = appDir.ioFile,
                    destinationDir = destinationDir,
                    workingDir = workingDir,
                    packageName = packageName.get(),
                    bundleName = bundleName.get(),
                    packageVersion = packageVersion.get(),
                    installDir = installDir.get(),
                    hdiutil = hdiutil.ioFile,
                    osascript = osascript.ioFile,
                    verbose = verbose.get(),
                    dmgFormat = dmgFormat.orNull,
                    dmgIconSize = dmgIconSize.orNull,
                    dmgWindowX = dmgWindowX.orNull,
                    dmgWindowY = dmgWindowY.orNull,
                    dmgWindowWidth = dmgWindowWidth.orNull,
                    dmgWindowHeight = dmgWindowHeight.orNull,
                    dmgTitle = dmgTitle.orNull,
                    dmgBackgroundColor = dmgBackgroundColor.orNull,
                    dmgBackgroundImage = dmgBackgroundImage.orNull?.asFile,
                    dmgContents = dmgContents.get().map { it.toConfig() },
                ),
            services = logger.asPackagingServices(runExternalTool.asCoreExec(logToConsole)),
        )
    }
}
