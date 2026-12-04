package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.internal.asCoreExec
import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.packaging.GraalvmWindowsResourcesRequest
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.TargetArch
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Generates and compiles Windows DPI-aware manifest, version info, and icon `.res` via
 * [NucleusPackaging.compileGraalvmWindowsResources].
 */
@DisableCachingByDefault(because = "Invokes Windows SDK rc.exe")
abstract class AbstractGenerateGraalvmWindowsResourcesTask : AbstractNucleusTask() {
    @get:Input
    abstract val packageName: Property<String>

    @get:Input
    abstract val packageVersion: Property<String>

    @get:Input
    abstract val copyright: Property<String>

    @get:Input
    abstract val displayName: Property<String>

    @get:Input
    abstract val imageName: Property<String>

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val iconFile: RegularFileProperty

    @get:Input
    abstract val targetArch: Property<TargetArch>

    @get:OutputFile
    abstract val outputResFile: RegularFileProperty

    /** Generates the `.manifest` and `.rc` script and compiles them into [outputResFile]. */
    @TaskAction
    fun generate() {
        val outRes = outputResFile.get().asFile
        NucleusPackaging.compileGraalvmWindowsResources(
            request =
                GraalvmWindowsResourcesRequest(
                    packageName = packageName.get(),
                    packageVersion = packageVersion.get(),
                    displayName = displayName.get(),
                    copyright = copyright.get(),
                    imageName = imageName.get(),
                    outputResFile = outRes,
                    iconFile = iconFile.orNull?.asFile,
                    workDir = outRes.parentFile,
                    targetArch = targetArch.get(),
                ),
            services = logger.asPackagingServices(execOperations.asCoreExec()),
        )
    }
}
