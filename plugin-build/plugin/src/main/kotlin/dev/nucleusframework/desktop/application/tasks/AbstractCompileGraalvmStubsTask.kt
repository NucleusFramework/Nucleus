package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.internal.asCoreExec
import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.packaging.GraalvmConfig
import dev.nucleusframework.packaging.GraalvmMacOSConfig
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.PackagingConfig
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Compiles macOS Objective-C/C linker stubs via [NucleusPackaging.compileGraalvmMacOsStubs].
 */
@DisableCachingByDefault(because = "Invokes system clang compiler")
abstract class AbstractCompileGraalvmStubsTask : AbstractNucleusTask() {
    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val cStubsSrc: RegularFileProperty

    @get:OutputFile
    abstract val outputObjFile: RegularFileProperty

    /** Compiles [cStubsSrc] (or the built-in macOS stub) into [outputObjFile]. */
    @TaskAction
    fun compile() {
        val outFile = outputObjFile.get().asFile
        NucleusPackaging.compileGraalvmMacOsStubs(
            config =
                PackagingConfig(
                    graalvm =
                        GraalvmConfig(
                            macOS =
                                GraalvmMacOSConfig(
                                    cStubsSrc = cStubsSrc.orNull?.asFile?.absolutePath,
                                ),
                        ),
                ),
            outputObjFile = outFile,
            workDir = outFile.parentFile,
            services = logger.asPackagingServices(execOperations.asCoreExec()),
        )
    }
}
