package dev.nucleusframework.cli.pipeline

import dev.nucleusframework.cli.config.S3PublishConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.cliFail
import dev.nucleusframework.desktop.application.internal.S3UploadConfig
import dev.nucleusframework.desktop.application.internal.UpdateFeedServer
import dev.nucleusframework.desktop.application.internal.UpdateFeedServerOptions
import dev.nucleusframework.desktop.application.internal.UpdateYmlChecksums
import dev.nucleusframework.desktop.application.internal.UpdateYmlGenerator
import dev.nucleusframework.desktop.application.internal.UpdateYmlMerger
import dev.nucleusframework.desktop.application.internal.UpdateYmlPublish
import dev.nucleusframework.desktop.application.internal.UpdateYmlS3Uploader
import java.io.File

/** Merged auto-update manifest ready to write to disk, publish to S3, or serve over HTTP. */
typealias MergedUpdateManifest = UpdateYmlPublish.MergedManifest

/** Options for the local loopback auto-update HTTP server (`nucleus update-yml serve`). */
typealias ServeFeedOptions = UpdateFeedServerOptions

/**
 * CLI facade over `:core`'s shared auto-update metadata, S3 upload, and loopback feed server engines.
 */
internal object UpdateFeedEngine {
    /** Generates [ymlFilename] in [outputDir] if not already created by electron-builder. */
    fun generateIfMissing(
        outputDir: File,
        ymlFilename: String,
        version: String,
        logger: CliLogger,
        artifactExtension: String? = null,
    ) = UpdateYmlGenerator.generateIfMissing(outputDir, ymlFilename, version, logger, artifactExtension)

    /** Deletes stale `<channel>*.yml` manifests in [outputDir] prior to packaging. */
    fun deleteManifests(outputDir: File) = UpdateYmlPublish.deleteManifests(outputDir)

    /** Discovers all per-format update YMLs in [dirs] and merges those sharing a manifest name. */
    fun discoverAndMerge(dirs: List<File>): List<MergedUpdateManifest> =
        UpdateYmlPublish.discoverAndMerge(dirs.filter(File::isDirectory))

    /** Merges multiple electron-builder update YML strings into a single deduplicated manifest. */
    fun merge(manifests: List<String>): String = UpdateYmlMerger.merge(manifests)

    /** Updates `sha512`, `size`, and optional `blockMapSize` for [fileName] inside [yaml]. */
    fun updateYamlEntry(
        yaml: String,
        fileName: String,
        newHash: String,
        newSize: Long,
        newBlockMapSize: Long? = null,
    ): String = UpdateYmlChecksums.updateYamlEntry(yaml, fileName, newHash, newSize, newBlockMapSize)

    /** Uploads merged [manifests] to S3 according to [s3Config]. */
    fun uploadToS3(
        manifests: List<MergedUpdateManifest>,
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

    /** Starts a local loopback HTTP update feed server serving merged manifests and artifacts. */
    fun serve(
        dirs: List<File>,
        options: ServeFeedOptions,
        logger: CliLogger,
    ) {
        try {
            UpdateFeedServer.serve(dirs, options, logger)
        } catch (e: IllegalStateException) {
            cliFail(e.message ?: "Failed to serve update feed")
        }
    }

    /** Parses an HTTP `Range: bytes=...` header against a file of [length] bytes. */
    internal fun parseRange(
        header: String,
        length: Long,
    ): Pair<Long, Long>? = UpdateFeedServer.parseRange(header, length)
}
