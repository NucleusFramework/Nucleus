package dev.nucleusframework.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import java.net.URI
import javax.inject.Inject

/**
 * Downloads a `.tgz` and unpacks it into [outputDir]. The URL is the only input, so a pinned
 * release is fetched once and then served from the build cache / up-to-date check.
 */
abstract class FetchArchiveTask
    @Inject
    constructor(
        private val archives: ArchiveOperations,
        private val files: FileSystemOperations,
    ) : DefaultTask() {
        /** The `.tgz` to download. */
        @get:Input
        abstract val url: Property<String>

        /** Where the archive is unpacked; its previous content is replaced. */
        @get:OutputDirectory
        abstract val outputDir: DirectoryProperty

        /** Downloads and unpacks the archive. */
        @TaskAction
        fun fetch() {
            val tgz = temporaryDir.resolve("archive.tgz")
            URI(url.get()).toURL().openStream().use { input -> tgz.outputStream().use(input::copyTo) }
            files.sync {
                from(archives.tarTree(archives.gzip(tgz)))
                into(outputDir)
            }
            tgz.delete()
        }
    }
