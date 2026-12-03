package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.NucleusLogger
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.regions.providers.DefaultAwsRegionProviderChain
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.ObjectCannedACL
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import java.io.File
import java.net.URI

/** Configuration for uploading merged auto-update manifests to S3-compatible storage. */
public data class S3UploadConfig(
    public val bucket: String,
    public val region: String? = null,
    public val pathPrefix: String? = null,
    public val acl: String? = null,
    public val endpoint: String? = null,
)

/** Uploads merged auto-update YAML manifests to S3 using the lightweight JDK URLConnection client. */
public object UpdateYmlS3Uploader {
    /**
     * Uploads every file in [files] to S3 according to [config].
     *
     * Throws [IllegalStateException] with a user-facing message on configuration or AWS SDK errors.
     */
    public fun upload(
        files: List<File>,
        config: S3UploadConfig,
        logger: NucleusLogger,
    ) {
        val bucket = config.bucket.takeIf { it.isNotBlank() }
        checkNotNull(bucket) { "S3 publishing is enabled but no S3 bucket is configured." }
        val cannedAcl = config.acl?.takeIf { it.isNotBlank() }?.let { ObjectCannedACL.fromValue(it) }

        buildS3Client(config.region, config.endpoint).use { s3 ->
            for (file in files) {
                val key = UpdateYmlPublish.s3Key(config.pathPrefix, file.name)
                val request =
                    PutObjectRequest
                        .builder()
                        .bucket(bucket)
                        .key(key)
                        .contentType("text/yaml")
                        .apply { if (cannedAcl != null) acl(cannedAcl) }
                        .build()
                logger.lifecycle("Uploading merged update manifest to s3://$bucket/$key")
                try {
                    s3.putObject(request, RequestBody.fromFile(file))
                } catch (e: SdkException) {
                    throw IllegalStateException(
                        "Failed to upload merged update manifest to s3://$bucket/$key: ${e.message}",
                        e,
                    )
                }
            }
        }
    }

    private fun buildS3Client(
        regionName: String?,
        endpoint: String?,
    ): S3Client {
        val region =
            regionName?.takeIf { it.isNotBlank() }?.let { Region.of(it) }
                ?: resolveDefaultRegion()
        return S3Client
            .builder()
            .region(region)
            .httpClientBuilder(UrlConnectionHttpClient.builder())
            .apply {
                endpoint?.takeIf { it.isNotBlank() }?.let { endpointOverride(URI.create(it)) }
            }.build()
    }

    private fun resolveDefaultRegion(): Region =
        try {
            DefaultAwsRegionProviderChain.builder().build().region
        } catch (e: SdkException) {
            throw IllegalStateException(
                "S3 publishing is enabled but no AWS region is configured. Set `s3.region`, " +
                    "or provide it via the AWS_REGION environment variable / a shared AWS config profile.",
                e,
            )
        }
}
