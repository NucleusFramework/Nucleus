/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.tasks

import dev.nucleusframework.desktop.application.internal.UpdateYmlPublish
import dev.nucleusframework.desktop.application.internal.asPackagingServices
import dev.nucleusframework.desktop.tasks.AbstractNucleusTask
import dev.nucleusframework.internal.utils.ioFile
import dev.nucleusframework.internal.utils.notNullProperty
import dev.nucleusframework.internal.utils.nullableProperty
import dev.nucleusframework.packaging.DistributionsConfig
import dev.nucleusframework.packaging.ExperimentalNucleusPackagingApi
import dev.nucleusframework.packaging.MergeUpdateYmlRequest
import dev.nucleusframework.packaging.NucleusPackaging
import dev.nucleusframework.packaging.PackagingConfig
import dev.nucleusframework.packaging.PublishConfig
import dev.nucleusframework.packaging.S3PublishConfig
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
    @OptIn(ExperimentalNucleusPackagingApi::class)
    @TaskAction
    fun run() {
        val willUpload = shouldUploadToS3()
        val config =
            PackagingConfig(
                nativeDistributions =
                    DistributionsConfig(
                        publish =
                            PublishConfig(
                                s3 =
                                    S3PublishConfig(
                                        enabled = s3Enabled.getOrElse(false),
                                        bucket = s3Bucket.orNull,
                                        region = s3Region.orNull,
                                        path = s3Path.orNull,
                                        acl = s3Acl.orNull,
                                    ),
                            ),
                    ),
            )
        try {
            val result =
                NucleusPackaging.mergeUpdateYml(
                    config = config,
                    request =
                        MergeUpdateYmlRequest(
                            inputDirs = perFormatOutputDirs.files.toList(),
                            outputDir = destinationDir.ioFile,
                            uploadToS3 = willUpload,
                            failWhenEmpty = willUpload,
                        ),
                    services = logger.asPackagingServices(),
                )
            if (result.writtenFiles.isNotEmpty() && !result.uploadedToS3) {
                logger.info("Not publishing in this build; merged manifest(s) written locally only.")
            }
        } catch (e: IllegalStateException) {
            throw GradleException(e.message ?: "Failed to merge or upload update manifests", e)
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
