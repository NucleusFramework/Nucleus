package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.dsl.FlathubArch
import dev.nucleusframework.desktop.application.internal.CoreFlathubGenerator
import dev.nucleusframework.desktop.application.internal.FlathubSpec
import dev.nucleusframework.desktop.application.internal.asNucleusLogger
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask

/**
 * Writes the Flathub repository of the app (`linux { flathub { } }`) into [outputDir]: the manifest
 * and, for a subset of architectures, `flathub.json`.
 */
@UntrackedTask(because = "Writes into a directory it does not own, such as a clone of the Flathub repository")
abstract class AbstractGenerateFlathubRepositoryTask : DefaultTask() {
    @get:Input
    abstract val spec: Property<FlathubSpec>

    @get:Input
    @get:Optional
    abstract val archiveUrl: Property<String>

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val localArchive: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /** Checks the spec, resolves and checks the archives, then writes the repository. */
    @TaskAction
    fun generate() {
        val hostArch =
            when (System.getProperty("os.arch")) {
                "aarch64", "arm64" -> FlathubArch.AARCH64
                else -> FlathubArch.X86_64
            }
        try {
            CoreFlathubGenerator.generate(
                spec = spec.get(),
                outputDir = outputDir.get().asFile,
                localArchive = localArchive.orNull?.asFile,
                archiveUrlTemplate = archiveUrl.orNull,
                hostArch = hostArch,
                logger = logger.asNucleusLogger(),
            )
        } catch (e: IllegalStateException) {
            throw GradleException(e.message ?: "Flathub repository generation failed", e)
        }
    }
}
