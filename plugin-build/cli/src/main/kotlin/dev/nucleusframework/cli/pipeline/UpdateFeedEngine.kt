package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.S3PublishConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.cliFail
import dev.nucleusframework.desktop.application.internal.S3UploadConfig
import dev.nucleusframework.desktop.application.internal.UpdateYmlPublish
import dev.nucleusframework.desktop.application.internal.UpdateYmlS3Uploader
import java.io.File

/**
 * CLI adapter uploading merged auto-update manifests to S3 via `:core`'s [UpdateYmlS3Uploader].
 */
internal object UpdateFeedEngine {
    /** Uploads merged [manifests] to S3 according to [s3Config]. */
    fun uploadToS3(
        manifests: List<UpdateYmlPublish.MergedManifest>,
        s3Config: S3PublishConfig,
        logger: CliLogger,
    ) {
        val bucket =
            s3Config.bucket?.takeIf { it.isNotBlank() }
                ?: cliFail("publish.s3.bucket must be set to upload update manifests to S3")
        val tmpDir = File.createTempFile("nucleus-s3-yml-", "").apply { delete(); mkdirs() }
        try {
            val files = manifests.map { m -> tmpDir.resolve(m.fileName).apply { writeText(m.content) } }
            UpdateYmlS3Uploader.upload(
                files = files,
                config =
                    S3UploadConfig(
                        bucket = bucket,
                        region = s3Config.region,
                        pathPrefix = s3Config.path,
                        acl = s3Config.acl,
                    ),
                logger = logger,
            )
        } catch (e: IllegalStateException) {
            cliFail(e.message ?: "Failed to upload merged update manifest to S3")
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
