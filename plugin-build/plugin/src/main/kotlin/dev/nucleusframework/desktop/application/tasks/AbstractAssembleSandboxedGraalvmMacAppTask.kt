package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.internal.asCoreExec
import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.SandboxedGraalvmMacAppRequest
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Gradle task wrapper assembling the Mac App Store sandboxed GraalVM `.app` bundle via
 * [NucleusPackaging.assembleSandboxedGraalvmMacApp].
 */
@DisableCachingByDefault(because = "Copies and signs an app bundle")
abstract class AbstractAssembleSandboxedGraalvmMacAppTask : AbstractNucleusTask() {
    /** The directory holding the regular `.app`. */
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val regularAppRoot: DirectoryProperty

    /** `<name>.app`. */
    @get:Input
    abstract val bundleName: Property<String>

    @get:Input
    abstract val executableName: Property<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val sandboxedBinary: RegularFileProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val nativeLibsDir: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val sandboxManifest: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val entitlementsFile: RegularFileProperty

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val provisioningProfile: RegularFileProperty

    @get:Input
    abstract val minimumSystemVersion: Property<String>

    @get:Input
    abstract val sdkVersion: Property<String>

    @get:OutputDirectory
    abstract val destinationDir: DirectoryProperty

    /** Copies the regular bundle, swaps in the sandboxed pieces, and signs the result. */
    @TaskAction
    fun assemble() {
        NucleusPackaging.assembleSandboxedGraalvmMacApp(
            request =
                SandboxedGraalvmMacAppRequest(
                    regularAppRoot = regularAppRoot.get().asFile,
                    bundleName = bundleName.get(),
                    executableName = executableName.get(),
                    sandboxedBinary = sandboxedBinary.get().asFile,
                    nativeLibsDir = nativeLibsDir.get().asFile,
                    sandboxManifest = sandboxManifest.get().asFile,
                    destinationDir = destinationDir.get().asFile,
                    entitlementsFile = entitlementsFile.orNull?.asFile,
                    provisioningProfile = provisioningProfile.orNull?.asFile,
                    minimumSystemVersion = minimumSystemVersion.get(),
                    sdkVersion = sdkVersion.get(),
                ),
            services = logger.asPackagingServices(execOperations.asCoreExec()),
        )
    }
}
