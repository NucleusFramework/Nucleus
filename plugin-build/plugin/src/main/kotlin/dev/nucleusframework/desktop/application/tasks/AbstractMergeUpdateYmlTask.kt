/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.internal.S3UploadConfig
import dev.nucleusframework.desktop.application.internal.UpdateYmlPublish
import dev.nucleusframework.desktop.application.internal.UpdateYmlS3Uploader
import dev.nucleusframework.desktop.application.internal.asNucleusLogger
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.internal.utils.ioFile
import dev.nucleusframework.internal.utils.notNullProperty
import dev.nucleusframework.internal.utils.nullableProperty
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Merges the per-format `<channel><osSuffix>.yml` auto-update manifests produced by the individual
 * electron-builder package runs (for the current OS) into a single union manifest and uploads it to
 * S3.
 */
@DisableCachingByDefault(because = "Publishes (uploads) the merged manifest; always re-runs with its package tasks")
abstract class AbstractMergeUpdateYmlTask : AbstractNucleusTask() {
    /** Output directories of the per-format package tasks; each may contain a `<channel><osSuffix>.yml`. */
    @get:Internal
    val perFormatOutputDirs: ConfigurableFileCollection = objects.fileCollection()

    @get:Input
    val s3Enabled: Property<Boolean> = objects.notNullProperty<Boolean>().apply { set(false) }

    @get:Input
    @get:Optional
    val s3Bucket: Property<String> = objects.nullableProperty()

    @get:Input
    @get:Optional
    val s3Region: Property<String> = objects.nullableProperty()

    @get:Input
    @get:Optional
    val s3Path: Property<String> = objects.nullableProperty()

    @get:Input
    @get:Optional
    val s3Acl: Property<String> = objects.nullableProperty()

    /** Publish mode from the `compose.electronBuilder.publishMode` Gradle property, if set. */
    @get:Input
    @get:Optional
    val publishMode: Property<String> = objects.nullableProperty()

    /** Publish mode from the DSL (`publish.publishMode`), used when no env var / property overrides it. */
    @get:Input
    val dslPublishMode: Property<String> = objects.notNullProperty<String>().apply { set("never") }

    @get:OutputDirectory
    val destinationDir: DirectoryProperty = objects.directoryProperty()

    /** Merges the per-format update manifests into [destinationDir] and uploads them to S3 when publishing. */
    @TaskAction
    fun run() {
        val dirs = perFormatOutputDirs.files.filter { it.isDirectory }
        val merged = UpdateYmlPublish.discoverAndMerge(dirs)
        val willUpload = shouldUploadToS3()

        if (merged.isEmpty()) {
            if (willUpload) {
                throw GradleException(
                    "Expected per-format '<channel>' update manifests in the package output directories " +
                        "to merge and upload to S3, but found none in: " +
                        "${dirs.joinToString { it.absolutePath }}. Check the electron-builder output.",
                )
            }
            logger.info("No update manifests found in ${dirs.size} format output dir(s); nothing to merge.")
            return
        }

        val outDir = destinationDir.ioFile.apply { mkdirs() }
        val writtenFiles =
            merged.map { manifest ->
                val file = outDir.resolve(manifest.fileName)
                file.writeText(manifest.content)
                logger.lifecycle("Merged update manifest written to ${file.canonicalPath}")
                file
            }

        if (willUpload) {
            val bucket = s3Bucket.orNull.orEmpty()
            try {
                UpdateYmlS3Uploader.upload(
                    files = writtenFiles,
                    config =
                        S3UploadConfig(
                            bucket = bucket,
                            region = s3Region.orNull,
                            pathPrefix = s3Path.orNull,
                            acl = s3Acl.orNull,
                        ),
                    logger = logger.asNucleusLogger(),
                )
            } catch (e: IllegalStateException) {
                throw GradleException(e.message ?: "Failed to upload merged update manifest to S3", e)
            }
        } else {
            logger.info("Not publishing in this build; merged manifest(s) written locally only.")
        }
    }

    private fun shouldUploadToS3(): Boolean {
        if (!s3Enabled.getOrElse(false)) return false
        val publishFlag =
            UpdateYmlPublish.resolvePublishFlag(
                anyProviderEnabled = true,
                envValue = System.getenv(UpdateYmlPublish.PUBLISH_MODE_ENV),
                propValue = publishMode.orNull,
                dslValue = dslPublishMode.getOrElse("never"),
            )
        return UpdateYmlPublish.shouldPublish(publishFlag, System.getenv())
    }
}
