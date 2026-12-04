package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.TargetArch
import dev.nucleusframework.packaging.TargetOs
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Splits the uber JAR the GraalVM native image is compiled from: the Nucleus JNI libraries of
 * [platformDir] go to [libsDir], to be shipped next to the executable, and [strippedJar] is the
 * same JAR without any library a Nucleus module lists, so native-image embeds none of them.
 * [droppedEntries] — Skiko's library, which the packaging copies beside the executable itself
 * (#821) — and the entries a module needs at packaging only (`widget-macos`'s WidgetKit extension)
 * are left out of [strippedJar] as well. Everything else — including other
 * `nucleus/native/` entries — is left as it is.
 *
 * Embedded libraries could only be loaded by extracting them to the user's cache on first launch;
 * next to the executable, `GraalVmInitializer`'s `java.library.path` resolves them directly.
 */
@DisableCachingByDefault(because = "Rewrites a local JAR; fast and not worth caching")
abstract class AbstractUnpackNucleusNativesTask : AbstractNucleusTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val uberJar: RegularFileProperty

    /** The `nucleus/native/<dir>/` of the image's platform, e.g. `win32-x64`. */
    @get:Input
    abstract val platformDir: Property<String>

    /**
     * Entries the packaging already copies next to the executable (Skiko's library), left out of
     * [strippedJar] so a resource glob cannot embed a second copy in the image (#821).
     */
    @get:Input
    abstract val droppedEntries: SetProperty<String>

    @get:OutputFile
    abstract val strippedJar: RegularFileProperty

    @get:OutputDirectory
    abstract val libsDir: DirectoryProperty

    /** Writes [strippedJar] and refills [libsDir] from [uberJar]. */
    @TaskAction
    fun unpack() {
        val source = uberJar.get().asFile
        val outJar = strippedJar.get().asFile
        val (targetOs, targetArch) = resolveTarget(platformDir.get())
        NucleusPackaging.unpackNucleusNatives(
            jars = listOf(source),
            mainJar = source,
            outJarsDir = outJar.parentFile,
            nativesDir = libsDir.get().asFile,
            targetOs = targetOs,
            targetArch = targetArch,
            services = logger.asPackagingServices(),
            droppedEntries = droppedEntries.get(),
            requireBundledMarker = false,
            singleOutputJar = outJar,
        )
    }

    private fun resolveTarget(platformDir: String): Pair<TargetOs, TargetArch> =
        when (platformDir) {
            "win32-x64" -> TargetOs.Windows to TargetArch.X64
            "win32-aarch64" -> TargetOs.Windows to TargetArch.Arm64
            "darwin-x64" -> TargetOs.MacOS to TargetArch.X64
            "darwin-aarch64" -> TargetOs.MacOS to TargetArch.Arm64
            "linux-x64" -> TargetOs.Linux to TargetArch.X64
            "linux-aarch64" -> TargetOs.Linux to TargetArch.Arm64
            else -> error("Unsupported Nucleus native platform directory: $platformDir")
        }
}
