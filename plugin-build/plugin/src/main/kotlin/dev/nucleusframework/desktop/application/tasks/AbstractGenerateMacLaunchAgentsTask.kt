package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.dsl.LaunchAgentDefinition
import dev.nucleusframework.desktop.application.internal.LaunchAgentPlistGenerator
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Writes the plists of `macOS { launchAgents { } }` into the `.app` bundle of a GraalVM native
 * image, as `AbstractJPackageTask` does for a JVM app. Must run before the bundle is signed: a
 * file added afterwards breaks the seal.
 */
@DisableCachingByDefault(because = "Writes a few small files into an app bundle")
abstract class AbstractGenerateMacLaunchAgentsTask : AbstractNucleusTask() {
    @get:Input
    internal abstract val agents: ListProperty<LaunchAgentDefinition>

    /** Name of the bundle's main executable, the program of an agent that declares none. */
    @get:Input
    abstract val executableName: Property<String>

    /** The bundle's `Contents/Library/LaunchAgents`. */
    @get:OutputDirectory
    abstract val destinationDir: DirectoryProperty

    /** Writes one `<label>.plist` per agent. */
    @TaskAction
    fun generate() {
        val destDir = destinationDir.get().asFile
        for (agent in agents.get()) {
            LaunchAgentPlistGenerator.generate(agent, destDir, executableName.get())
        }
    }
}
