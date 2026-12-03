package dev.nucleusframework.packaging

import dev.nucleusframework.desktop.application.internal.S3UploadConfig
import dev.nucleusframework.desktop.application.internal.UpdateFeedServer
import dev.nucleusframework.desktop.application.internal.UpdateFeedServerOptions
import dev.nucleusframework.desktop.application.internal.UpdateYmlPublish
import dev.nucleusframework.desktop.application.internal.UpdateYmlS3Uploader
import java.io.File

/**
 * Inputs for [NucleusPackaging.mergeUpdateYml], merging per-format auto-update manifests
 * (`<channel>*.yml`) into unified manifests and optionally uploading them to S3.
 */
@ExperimentalNucleusPackagingApi
public data class MergeUpdateYmlRequest(
    /** Per-format package output directories containing `<channel>*.yml` manifests. */
    val inputDirs: List<File>,
    /** Destination directory receiving the merged `<channel>*.yml` files. */
    val outputDir: File,
    /** When `true`, uploads the merged manifests to S3 using `nativeDistributions.publish.s3`. */
    val uploadToS3: Boolean = false,
    /** When `true`, throws if no manifests are discovered in [inputDirs]. */
    val failWhenEmpty: Boolean = false,
)

/** Result of [NucleusPackaging.mergeUpdateYml]. */
@ExperimentalNucleusPackagingApi
public data class MergeUpdateYmlResult(
    /** Written merged `<channel>*.yml` files inside `outputDir`. */
    val writtenFiles: List<File>,
    /** `true` when merged manifests were uploaded to S3. */
    val uploadedToS3: Boolean,
)

/**
 * Inputs for [NucleusPackaging.serveUpdateFeed], serving merged auto-update manifests and
 * companion package artifacts over a loopback HTTP server (with Range, throttling, and latency).
 */
@ExperimentalNucleusPackagingApi
public data class ServeUpdateFeedRequest(
    /** Per-format package output directories to serve. */
    val inputDirs: List<File>,
    /** Loopback TCP port (use `0` for an ephemeral OS-assigned port). */
    val port: Int = UpdateFeedServer.DEFAULT_PORT,
    /** Optional bandwidth throttle in bytes per second. */
    val throttleBytesPerSecond: Long? = null,
    /** Optional artificial response delay in milliseconds. */
    val latencyMillis: Long? = null,
    /** Optional auto-shutdown timeout in seconds (`null` runs until interrupted). */
    val timeoutSeconds: Long? = null,
    /** Optional callback returning extra banner lines formatted with the listening base URL. */
    val extraBannerLines: ((String) -> List<String>)? = null,
)

@OptIn(ExperimentalNucleusPackagingApi::class)
internal object UpdateFeedStep {
    fun merge(
        config: PackagingConfig,
        request: MergeUpdateYmlRequest,
        services: PackagingServices,
    ): MergeUpdateYmlResult {
        val existingDirs = request.inputDirs.filter { it.isDirectory }
        val merged = UpdateYmlPublish.discoverAndMerge(existingDirs)
        if (merged.isEmpty()) {
            if (request.failWhenEmpty || request.uploadToS3) {
                error(
                    "No update manifests (<channel>*.yml) found in: " +
                        existingDirs.joinToString { it.absolutePath },
                )
            }
            services.logger.info(
                "No update manifests found in ${existingDirs.size} format output dir(s); nothing to merge.",
            )
            return MergeUpdateYmlResult(emptyList(), uploadedToS3 = false)
        }

        val outDir = request.outputDir.apply { mkdirs() }
        val written =
            merged.map { manifest ->
                val file = outDir.resolve(manifest.fileName)
                file.writeText(manifest.content)
                services.logger.lifecycle("Merged update manifest written to ${file.canonicalPath}")
                file
            }

        if (request.uploadToS3) {
            val s3 = config.nativeDistributions.publish.s3
            val bucket =
                s3.bucket?.takeIf { it.isNotBlank() }
                    ?: error("publish.s3.bucket must be set to upload update manifests to S3")
            UpdateYmlS3Uploader.upload(
                files = written,
                config =
                    S3UploadConfig(
                        bucket = bucket,
                        region = s3.region,
                        pathPrefix = s3.path,
                        acl = s3.acl,
                    ),
                logger = services.logger,
            )
            return MergeUpdateYmlResult(written, uploadedToS3 = true)
        }
        return MergeUpdateYmlResult(written, uploadedToS3 = false)
    }

    fun serve(
        request: ServeUpdateFeedRequest,
        services: PackagingServices,
    ) {
        val options =
            UpdateFeedServerOptions(
                port = request.port,
                throttleBytesPerSecond = request.throttleBytesPerSecond,
                latencyMillis = request.latencyMillis,
                timeoutSeconds = request.timeoutSeconds,
            )
        UpdateFeedServer.serve(
            outputDirs = request.inputDirs,
            options = options,
            logger = services.logger,
            extraBannerLines = request.extraBannerLines ?: { emptyList() },
        )
    }
}
