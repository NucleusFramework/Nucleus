package dev.nucleusframework.cli.pipeline

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.nucleusframework.cli.config.S3PublishConfig
import dev.nucleusframework.cli.core.CliLogger
import dev.nucleusframework.cli.core.FileUtils
import dev.nucleusframework.cli.core.cliFail
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.ObjectCannedACL
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private val SKIP_EXTENSIONS = setOf("yml", "yaml", "blockmap", "json", "sig", "asc", "nsh", "tpl")
private val MANIFEST_NAME_REGEX = Regex("""^(latest|beta|alpha)(-[a-z0-9]+)?\.yml$""")
private const val VERSION_BOUNDARY = """(?<![\w.]){v}(?![\w]|\.\d)"""
private const val HTTP_OK = 200
private const val HTTP_PARTIAL_CONTENT = 206
private const val HTTP_NOT_FOUND = 404
private const val HTTP_RANGE_NOT_SATISFIABLE = 416
private const val BUFFER_SIZE = 64 * 1024
private const val THROTTLE_TICKS_PER_SECOND = 20
private const val NANOS_PER_SECOND = 1_000_000_000L
private const val NANOS_PER_MILLI = 1_000_000L
private val UNSATISFIABLE = -1L to -1L

/** Merged auto-update manifest ready to write to disk, publish to S3, or serve over HTTP. */
data class MergedUpdateManifest(
    val fileName: String,
    val content: String,
)

/** Options for the local loopback auto-update HTTP server (`nucleus update-yml serve`). */
data class ServeFeedOptions(
    val port: Int = 8421,
    val throttleBytesPerSecond: Long? = null,
    val latencyMillis: Long? = null,
    val timeoutSeconds: Long? = null,
)

/**
 * Handles electron-builder-compatible auto-update metadata (`latest-*.yml`):
 * - Generation when electron-builder does not write a manifest natively (`generateIfMissing`).
 * - Checksum/size refresh after post-processing (`updateYamlEntry`).
 * - Merging per-format manifests into a unified multi-artifact manifest (`merge`, `discoverAndMerge`).
 * - S3 upload via AWS SDK v2 (`uploadToS3`).
 * - Local loopback HTTP feed server with byte-range, latency, and bandwidth throttle (`serve`).
 */
internal object UpdateFeedEngine {
    /** Generates [ymlFilename] in [outputDir] if not already created by electron-builder. */
    fun generateIfMissing(
        outputDir: File,
        ymlFilename: String,
        version: String,
        logger: CliLogger,
        artifactExtension: String? = null,
    ) {
        val ymlFile = outputDir.resolve(ymlFilename)
        if (ymlFile.isFile) {
            logger.debug("Auto-update metadata already exists: ${ymlFile.name}")
            return
        }
        val candidates =
            outputDir
                .listFiles { f ->
                    f.isFile &&
                        !f.name.startsWith(".") &&
                        f.extension.lowercase(Locale.ROOT) !in SKIP_EXTENSIONS &&
                        (artifactExtension == null || f.extension.equals(artifactExtension, ignoreCase = true))
                }?.sortedBy { it.name }
                .orEmpty()

        val artifacts = currentArtifacts(candidates, version)
        if (artifacts.isEmpty()) {
            logger.debug("No artifacts matching extension=$artifactExtension in ${outputDir.absolutePath}")
            return
        }

        val releaseDate =
            DateTimeFormatter
                .ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
                .withZone(ZoneOffset.UTC)
                .format(Instant.now())

        val first = artifacts.first()
        val firstHash = FileUtils.sha512Base64(first)
        val content =
            buildString {
                appendLine("version: $version")
                appendLine("files:")
                for (file in artifacts) {
                    val hash = if (file == first) firstHash else FileUtils.sha512Base64(file)
                    appendLine("  - url: ${file.name}")
                    appendLine("    sha512: $hash")
                    appendLine("    size: ${file.length()}")
                    val blockmap = outputDir.resolve("${file.name}.blockmap")
                    if (blockmap.isFile) {
                        appendLine("    blockMapSize: ${blockmap.length()}")
                    }
                }
                appendLine("path: ${first.name}")
                appendLine("sha512: $firstHash")
                appendLine("releaseDate: '$releaseDate'")
            }

        ymlFile.writeText(content)
        logger.lifecycle("Generated auto-update metadata: ${ymlFile.name}")
    }

    /** Deletes stale `<channel>*.yml` manifests in [outputDir] prior to packaging. */
    fun deleteManifests(outputDir: File) {
        outputDir
            .listFiles { f -> f.isFile && MANIFEST_NAME_REGEX.matches(f.name) }
            ?.forEach { it.delete() }
    }

    /** Discovers all per-format update YMLs in [dirs] and merges those sharing a manifest name. */
    fun discoverAndMerge(dirs: List<File>): List<MergedUpdateManifest> {
        val grouped = linkedMapOf<String, MutableList<String>>()
        for (dir in dirs.filter(File::isDirectory)) {
            dir
                .listFiles { f -> f.isFile && MANIFEST_NAME_REGEX.matches(f.name) }
                ?.sortedBy { it.name }
                ?.forEach { file ->
                    grouped.getOrPut(file.name) { mutableListOf() }.add(file.readText())
                }
        }
        return grouped.entries.sortedBy { it.key }.map { (name, manifests) ->
            MergedUpdateManifest(name, merge(manifests))
        }
    }

    /** Merges multiple electron-builder update YML strings into a single deduplicated manifest. */
    fun merge(manifests: List<String>): String {
        require(manifests.isNotEmpty()) { "Cannot merge an empty list of update manifests" }
        val parsed = manifests.map(::parseManifest)
        val version =
            parsed.firstNotNullOfOrNull { it.version }
                ?: cliFail("None of the update manifests declares a version")

        val byUrl = linkedMapOf<String, ManifestEntry>()
        for (m in parsed) {
            for (entry in m.entries) byUrl.putIfAbsent(entry.url, entry)
        }
        val entries = byUrl.values.sortedBy { it.url }
        require(entries.isNotEmpty()) { "None of the update manifests lists any files" }

        val releaseDate = parsed.mapNotNull { it.releaseDate }.maxOrNull()
        val first = entries.first()

        return buildString {
            appendLine("version: $version")
            appendLine("files:")
            for (entry in entries) {
                appendLine("  - url: ${entry.url}")
                entry.sha512?.let { appendLine("    sha512: $it") }
                entry.size?.let { appendLine("    size: $it") }
                entry.blockMapSize?.let { appendLine("    blockMapSize: $it") }
            }
            appendLine("path: ${first.url}")
            first.sha512?.let { appendLine("sha512: $it") }
            releaseDate?.let { appendLine("releaseDate: $it") }
        }
    }

    /** Updates `sha512`, `size`, and optional `blockMapSize` for [fileName] inside [yaml]. */
    fun updateYamlEntry(
        yaml: String,
        fileName: String,
        newHash: String,
        newSize: Long,
        newBlockMapSize: Long? = null,
    ): String {
        val lines = yaml.lines().toMutableList()
        var i = 0
        var topLevelPath: String? = null

        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trimStart()
            if (isUrlEntry(trimmed) && extractUrl(trimmed) == fileName) {
                i = updateFileFields(lines, i + 1, newHash, newSize, newBlockMapSize)
            } else {
                val isTopLevel = !line.startsWith(" ") && !line.startsWith("\t")
                if (isTopLevel && trimmed.startsWith("path:")) {
                    topLevelPath = trimmed.removePrefix("path:").trim()
                }
                if (isTopLevel && trimmed.startsWith("sha512:") && topLevelPath == fileName) {
                    lines[i] = "sha512: $newHash"
                }
                i++
            }
        }
        return lines.joinToString("\n")
    }

    /** Uploads merged [manifests] to S3 according to [s3Config]. */
    fun uploadToS3(
        manifests: List<MergedUpdateManifest>,
        s3Config: S3PublishConfig,
        logger: CliLogger,
    ) {
        val bucket =
            s3Config.bucket?.takeIf { it.isNotBlank() }
                ?: cliFail("publish.s3.bucket must be set to upload update manifests to S3")
        val region = s3Config.region?.takeIf { it.isNotBlank() } ?: "us-east-1"
        val prefix = s3Config.path?.trim('/')?.takeIf { it.isNotEmpty() }?.let { "$it/" }.orEmpty()

        S3Client
            .builder()
            .region(Region.of(region))
            .httpClientBuilder(UrlConnectionHttpClient.builder())
            .build()
            .use { client ->
                for (manifest in manifests) {
                    val key = "$prefix${manifest.fileName}"
                    val req =
                        PutObjectRequest
                            .builder()
                            .bucket(bucket)
                            .key(key)
                            .contentType("text/yaml")
                            .apply {
                                s3Config.acl?.takeIf { it.isNotBlank() }?.let { acl(ObjectCannedACL.fromValue(it)) }
                            }.build()
                    client.putObject(req, RequestBody.fromString(manifest.content))
                    logger.lifecycle("Uploaded s3://$bucket/$key")
                }
            }
    }

    /** Starts a local loopback HTTP update feed server serving merged manifests and artifacts. */
    fun serve(
        dirs: List<File>,
        options: ServeFeedOptions,
        logger: CliLogger,
    ) {
        val existingDirs = dirs.filter(File::isDirectory)
        val manifests = discoverAndMerge(existingDirs).associate { it.fileName to it.content.toByteArray() }
        if (manifests.isEmpty()) {
            cliFail(
                "No update manifests found in ${existingDirs.joinToString { it.absolutePath }}. " +
                    "Package an auto-updatable format first.",
            )
        }
        val executor =
            Executors.newCachedThreadPool { r ->
                Thread(r, "nucleus-update-feed").apply { isDaemon = true }
            }
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), options.port), 0)
        server.executor = executor
        server.createContext("/") { ex -> handleRequest(ex, existingDirs, manifests, options, logger) }
        server.start()

        val url = "http://127.0.0.1:${server.address.port}"
        logger.lifecycle("Serving update feed at $url")
        manifests.forEach { (name, bytes) ->
            val version =
                String(bytes).lineSequence().firstOrNull { it.startsWith("version:") }?.substringAfter(':')?.trim()
            logger.lifecycle("  $name -> $version")
        }
        logger.lifecycle("Point your app at it with: NUCLEUS_UPDATER_FEED_URL=$url")

        try {
            val timeout = options.timeoutSeconds
            if (timeout != null) Thread.sleep(TimeUnit.SECONDS.toMillis(timeout)) else Thread.sleep(Long.MAX_VALUE)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            server.stop(0)
            executor.shutdownNow()
            logger.lifecycle("Update feed server stopped.")
        }
    }

    /** Parses a single `bytes=a-b`, `bytes=a-`, or `bytes=-n` HTTP Range header. */
    internal fun parseRange(
        header: String,
        length: Long,
    ): Pair<Long, Long>? {
        val spec = header.trim()
        if (!spec.startsWith("bytes=") || ',' in spec) return null
        val parts = spec.removePrefix("bytes=").split('-', limit = 2)
        if (parts.size != 2) return null
        val (first, last) = parts
        val range =
            if (first.isBlank()) {
                val suffix = last.trim().toLongOrNull() ?: return null
                (length - suffix).coerceAtLeast(0) to length - 1
            } else {
                val begin = first.trim().toLongOrNull() ?: return null
                val end = last.trim().takeIf { it.isNotEmpty() }?.toLongOrNull() ?: (length - 1)
                begin to minOf(end, length - 1)
            }
        return if (range.first > range.second || range.first >= length) UNSATISFIABLE else range
    }
}

private data class ManifestEntry(
    val url: String,
    val sha512: String?,
    val size: String?,
    val blockMapSize: String?,
)

private data class ParsedManifest(
    val version: String?,
    val releaseDate: String?,
    val entries: List<ManifestEntry>,
)

private fun handleRequest(
    exchange: HttpExchange,
    dirs: List<File>,
    manifests: Map<String, ByteArray>,
    options: ServeFeedOptions,
    logger: CliLogger,
) {
    try {
        options.latencyMillis?.let(Thread::sleep)
        val name = exchange.requestURI.path.trimStart('/')
        val range = exchange.requestHeaders.getFirst("Range")
        logger.lifecycle("${exchange.requestMethod} /$name${range?.let { " [$it]" }.orEmpty()}")
        val forbidden = '/' in name || '\\' in name || name.startsWith("..")
        if (exchange.requestMethod !in setOf("GET", "HEAD") || forbidden) {
            exchange.sendResponseHeaders(HTTP_NOT_FOUND, -1)
            return
        }
        manifests[name]?.let { body ->
            exchange.responseHeaders.add("Content-Type", "text/yaml")
            exchange.sendResponseHeaders(HTTP_OK, body.size.toLong())
            if (exchange.requestMethod == "GET") exchange.responseBody.write(body)
            return
        }
        val file = dirs.map { it.resolve(name) }.firstOrNull(File::isFile)
        if (file == null) {
            exchange.sendResponseHeaders(HTTP_NOT_FOUND, -1)
            return
        }
        serveFile(exchange, file, range, options.throttleBytesPerSecond)
    } catch (_: IOException) {
        // Client disconnected.
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    } finally {
        exchange.close()
    }
}

private fun serveFile(
    exchange: HttpExchange,
    file: File,
    range: String?,
    throttleRate: Long?,
) {
    val length = file.length()
    val requested = range?.let { UpdateFeedEngine.parseRange(it, length) }
    exchange.responseHeaders.add("Accept-Ranges", "bytes")
    if (requested == UNSATISFIABLE) {
        exchange.responseHeaders.add("Content-Range", "bytes */$length")
        exchange.sendResponseHeaders(HTTP_RANGE_NOT_SATISFIABLE, -1)
        return
    }
    val (start, endInclusive) = requested ?: (0L to length - 1)
    val count = endInclusive - start + 1
    val status = if (requested != null) HTTP_PARTIAL_CONTENT else HTTP_OK
    if (requested != null) {
        exchange.responseHeaders.add("Content-Range", "bytes $start-$endInclusive/$length")
    }
    if (exchange.requestMethod == "HEAD") {
        exchange.responseHeaders.add("Content-Length", count.toString())
        exchange.sendResponseHeaders(status, -1)
        return
    }
    exchange.sendResponseHeaders(status, if (count == 0L) -1 else count)
    if (count > 0) copyRange(file, start, count, exchange.responseBody, throttleRate)
}

private fun copyRange(
    file: File,
    start: Long,
    count: Long,
    out: OutputStream,
    throttleRate: Long?,
) {
    val rate = throttleRate?.takeIf { it > 0 }
    val chunk =
        rate?.let { (it / THROTTLE_TICKS_PER_SECOND).coerceIn(1, BUFFER_SIZE.toLong()).toInt() }
            ?: BUFFER_SIZE
    val buffer = ByteArray(chunk)
    val began = System.nanoTime()
    var sent = 0L
    RandomAccessFile(file, "r").use { input ->
        input.seek(start)
        while (sent < count) {
            val read = input.read(buffer, 0, minOf(chunk.toLong(), count - sent).toInt())
            if (read < 0) break
            out.write(buffer, 0, read)
            sent += read
            if (rate != null) {
                val aheadMs = (sent * NANOS_PER_SECOND / rate - (System.nanoTime() - began)) / NANOS_PER_MILLI
                if (aheadMs > 0) Thread.sleep(aheadMs)
            }
        }
    }
}

private fun currentArtifacts(
    candidates: List<File>,
    version: String,
): List<File> {
    val regex = VERSION_BOUNDARY.replace("{v}", Regex.escape(version)).toRegex()
    val versioned = candidates.filter { regex.containsMatchIn(it.name) }
    if (versioned.isNotEmpty()) return versioned
    return listOfNotNull(candidates.maxByOrNull { it.lastModified() })
}

private fun parseManifest(manifest: String): ParsedManifest {
    var version: String? = null
    var releaseDate: String? = null
    val entries = mutableListOf<ManifestEntry>()
    var inFiles = false
    var url: String? = null
    var sha512: String? = null
    var size: String? = null
    var blockMapSize: String? = null

    fun flush() {
        val u = url ?: return
        entries += ManifestEntry(u, sha512, size, blockMapSize)
        url = null
        sha512 = null
        size = null
        blockMapSize = null
    }

    for (line in manifest.lines()) {
        when {
            line.startsWith("version: ") -> version = line.removePrefix("version: ").trim()
            line.startsWith("releaseDate: ") -> releaseDate = line.removePrefix("releaseDate: ").trim()
            line == "files:" -> inFiles = true
            inFiles && line.startsWith("  - url: ") -> {
                flush()
                url = line.removePrefix("  - url: ").trim()
            }
            inFiles && url != null && line.startsWith("    ") -> {
                val field = line.trim()
                when {
                    field.startsWith("sha512: ") -> sha512 = field.removePrefix("sha512: ")
                    field.startsWith("size: ") -> size = field.removePrefix("size: ")
                    field.startsWith("blockMapSize: ") -> blockMapSize = field.removePrefix("blockMapSize: ")
                }
            }
            line.isNotBlank() && !line.startsWith(" ") -> {
                flush()
                inFiles = false
            }
        }
    }
    flush()
    return ParsedManifest(version, releaseDate, entries)
}

private fun isUrlEntry(trimmed: String): Boolean = trimmed.startsWith("- url:") || trimmed.startsWith("-url:")

private fun extractUrl(trimmed: String): String =
    trimmed.removePrefix("-").trimStart().removePrefix("url:").trim()

private fun updateFileFields(
    lines: MutableList<String>,
    startIndex: Int,
    newHash: String,
    newSize: Long,
    newBlockMapSize: Long?,
): Int {
    var i = startIndex
    var done = false
    while (i < lines.size && !done) {
        val trimmed = lines[i].trimStart()
        if (isUrlEntry(trimmed) || (!lines[i].startsWith(" ") && trimmed.contains(":"))) {
            done = true
        } else {
            val indent = " ".repeat(lines[i].length - trimmed.length)
            when {
                trimmed.startsWith("sha512:") -> {
                    lines[i] = "${indent}sha512: $newHash"
                    i++
                }
                trimmed.startsWith("size:") -> {
                    lines[i] = "${indent}size: $newSize"
                    i++
                }
                trimmed.startsWith("blockMapSize:") && newBlockMapSize == null -> lines.removeAt(i)
                trimmed.startsWith("blockMapSize:") -> {
                    lines[i] = "${indent}blockMapSize: $newBlockMapSize"
                    i++
                }
                else -> i++
            }
        }
    }
    return i
}
