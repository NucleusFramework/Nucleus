package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.ResolvedAppProperties
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Writes `nucleus/nucleus-app.properties` into [outputDir]: the app metadata (id, version, vendor, name, AUMID,
 * startup identifiers) and the enabled runtime optimizations, read back at run time by the Nucleus runtime.
 */
@DisableCachingByDefault(because = "Lightweight task that writes a single properties file")
abstract class AbstractGenerateAppPropertiesTask : DefaultTask() {
    @get:Input
    abstract val appId: Property<String>

    @get:Input
    @get:Optional
    abstract val appVersion: Property<String>

    @get:Input
    @get:Optional
    abstract val appVendor: Property<String>

    @get:Input
    @get:Optional
    abstract val appDescription: Property<String>

    @get:Input
    @get:Optional
    abstract val appName: Property<String>

    @get:Input
    @get:Optional
    abstract val appAumid: Property<String>

    @get:Input
    @get:Optional
    abstract val startupWmClass: Property<String>

    @get:Input
    @get:Optional
    abstract val linuxDesktopEntryId: Property<String>

    @get:Input
    @get:Optional
    abstract val startupTaskId: Property<String>

    @get:Input
    @get:Optional
    abstract val windowsWidgetsClsid: Property<String>

    @get:Input
    @get:Optional
    abstract val idleGc: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val partialRedraw: Property<Boolean>

    @get:Input
    @get:Optional
    abstract val mallocArenas: Property<Boolean>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /** Writes the properties file via [NucleusPackaging.writeAppProperties]. */
    @TaskAction
    fun generate() {
        val id = appId.get()
        NucleusPackaging.writeAppProperties(
            properties =
                ResolvedAppProperties(
                    appId = id,
                    appVersion = appVersion.orNull,
                    appVendor = appVendor.orNull,
                    appDescription = appDescription.orNull,
                    appName = appName.orNull,
                    appAumid = appAumid.orNull ?: id,
                    startupWmClass = startupWmClass.orNull,
                    linuxDesktopEntryId = linuxDesktopEntryId.orNull,
                    startupTaskId = startupTaskId.orNull,
                    windowsWidgetsClsid = windowsWidgetsClsid.orNull,
                    idleGc = idleGc.getOrElse(false),
                    partialRedraw = partialRedraw.getOrElse(false),
                    mallocArenas = mallocArenas.getOrElse(false),
                ),
            outputDir = outputDir.get().asFile,
            createMetadataJar = false,
        )
    }
}
