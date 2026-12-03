package dev.nucleusframework.desktop.application.internal

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.nucleusframework.packaging.NucleusLogger
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Options controlling the local loopback auto-update feed HTTP server. */
public data class UpdateFeedServerOptions(
    public val port: Int = DEFAULT_PORT,
    public val throttleBytesPerSecond: Long? = null,
    public val latencyMillis: Long? = null,
    public val timeoutSeconds: Long? = null,
) {
    /** Default port constant. */
    public companion object {
        public const val DEFAULT_PORT: Int = 8421
    }
}

/**
 * Serves merged auto-update manifests and packaged artifacts over loopback HTTP (`127.0.0.1`),
 * supporting `Range` requests, optional simulated latency, and bandwidth throttling.
 */
public object UpdateFeedServer {
    /** Default loopback HTTP port. */
    public const val DEFAULT_PORT: Int = UpdateFeedServerOptions.DEFAULT_PORT

    private const val HTTP_OK = 200
    private const val HTTP_PARTIAL_CONTENT = 206
    private const val HTTP_NOT_FOUND = 404
    private const val HTTP_RANGE_NOT_SATISFIABLE = 416
    private const val BUFFER_SIZE = 64 * 1024
    private const val THROTTLE_TICKS_PER_SECOND = 20
    private const val NANOS_PER_SECOND = 1_000_000_000L
    private const val NANOS_PER_MILLI = 1_000_000L
    private val UNSATISFIABLE = -1L to -1L

    /**
     * Discovers and merges manifests across [outputDirs] and serves them with their sibling
     * artifacts until interrupted or [options.timeoutSeconds] elapses.
     */
    public fun serve(
        outputDirs: List<File>,
        options: UpdateFeedServerOptions,
        logger: NucleusLogger,
        extraBannerLines: (url: String) -> List<String> = { emptyList() },
    ) {
        val dirs = outputDirs.filter(File::isDirectory)
        val manifests = UpdateYmlPublish.discoverAndMerge(dirs).associate { it.fileName to it.content.toByteArray() }
        check(manifests.isNotEmpty()) {
            "No update manifest in ${dirs.joinToString()}: package an auto-updatable format first " +
                "(NSIS, MSI, DMG, macOS ZIP, AppImage, DEB, RPM)."
        }

        val executor =
            Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "nucleus-update-feed").apply { isDaemon = true }
            }
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), options.port), 0)
        server.executor = executor
        server.createContext("/") { exchange -> handle(exchange, dirs, manifests, options, logger) }
        server.start()

        val url = "http://127.0.0.1:${server.address.port}"
        logger.lifecycle(
            buildString {
                appendLine("Serving the update feed at $url")
                manifests.forEach { (name, content) ->
                    val version =
                        String(content)
                            .lineSequence()
                            .firstOrNull { it.startsWith("version:") }
                            ?.substringAfter(':')
                            ?.trim()
                    appendLine("  $name -> $version")
                }
                appendLine("Point the app at it with NUCLEUS_UPDATER_FEED_URL=$url")
                extraBannerLines(url).forEach { appendLine(it) }
                append("Press Ctrl+C to stop.")
            },
        )
        try {
            val timeout = options.timeoutSeconds
            if (timeout != null) Thread.sleep(TimeUnit.SECONDS.toMillis(timeout)) else Thread.sleep(Long.MAX_VALUE)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            server.stop(0)
            executor.shutdownNow()
            logger.lifecycle("Update feed stopped.")
        }
    }

    /** Parses a single `bytes=a-b`, `bytes=a-` or `bytes=-n` range; `null` for anything else. */
    public fun parseRange(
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

    private fun handle(
        exchange: HttpExchange,
        dirs: List<File>,
        manifests: Map<String, ByteArray>,
        options: UpdateFeedServerOptions,
        logger: NucleusLogger,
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
                if (exchange.requestMethod == "HEAD") {
                    exchange.responseHeaders.add("Content-Length", body.size.toString())
                    exchange.sendResponseHeaders(HTTP_OK, -1)
                } else {
                    exchange.sendResponseHeaders(HTTP_OK, body.size.toLong())
                    exchange.responseBody.write(body)
                }
                return
            }
            val file = dirs.map { File(it, name) }.firstOrNull(File::isFile)
            if (file == null) {
                exchange.sendResponseHeaders(HTTP_NOT_FOUND, -1)
                return
            }
            serveFile(exchange, file, range, options.throttleBytesPerSecond)
        } catch (_: IOException) {
            // The client went away.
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
        throttleBytesPerSecond: Long?,
    ) {
        val length = file.length()
        val requested = range?.let { parseRange(it, length) }
        exchange.responseHeaders.add("Accept-Ranges", "bytes")
        if (requested == UNSATISFIABLE) {
            exchange.responseHeaders.add("Content-Range", "bytes */$length")
            exchange.sendResponseHeaders(HTTP_RANGE_NOT_SATISFIABLE, -1)
            return
        }
        val (start, endInclusive) = requested ?: (0L to length - 1)
        val count = endInclusive - start + 1
        val status = if (requested != null) HTTP_PARTIAL_CONTENT else HTTP_OK
        if (requested != null) exchange.responseHeaders.add("Content-Range", "bytes $start-$endInclusive/$length")
        if (exchange.requestMethod == "HEAD") {
            exchange.responseHeaders.add("Content-Length", count.toString())
            exchange.sendResponseHeaders(status, -1)
            return
        }
        exchange.sendResponseHeaders(status, if (count == 0L) -1 else count)
        if (count > 0) copy(file, start, count, exchange.responseBody, throttleBytesPerSecond)
    }

    private fun copy(
        file: File,
        start: Long,
        count: Long,
        out: OutputStream,
        throttleBytesPerSecond: Long?,
    ) {
        val rate = throttleBytesPerSecond?.takeIf { it > 0 }
        val chunk =
            rate?.let { (it / THROTTLE_TICKS_PER_SECOND).coerceIn(1, BUFFER_SIZE.toLong()).toInt() } ?: BUFFER_SIZE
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
                    val aheadMillis = (sent * NANOS_PER_SECOND / rate - (System.nanoTime() - began)) / NANOS_PER_MILLI
                    if (aheadMillis > 0) Thread.sleep(aheadMillis)
                }
            }
        }
    }
}
