package dev.nucleusframework.mediaplayer.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.nucleusframework.mediaplayer.MediaDataSource
import dev.nucleusframework.mediaplayer.MediaDataSources
import dev.nucleusframework.mediaplayer.util.TaggedLogger
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLEncoder
import java.util.concurrent.Executors

private val logger = TaggedLogger("DataSourceServer")

/**
 * Media Foundation, AVFoundation and GStreamer only open URLs: an app's [MediaDataSource] reaches
 * them through this loopback HTTP server, which serves `nucleus-data://<id>/<name>` at
 * `http://127.0.0.1:<port>/<id>/<name>` with byte ranges (the engines seek with them). The file
 * name stays last in the path, so the engines still recognize the container by its extension.
 */
internal object DataSourceServer {
    private val server: HttpServer by lazy {
        HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            executor = Executors.newCachedThreadPool { r -> Thread(r, "media-data-source").apply { isDaemon = true } }
            createContext("/") { exchange -> exchange.use(::serve) }
            start()
        }
    }

    /** [uri]'s loopback URL when it is a registered [MediaDataSources] URI, else null. */
    fun uriFor(uri: String): String? {
        val id = MediaDataSources.idOf(uri) ?: return null
        val name = URLEncoder.encode(MediaDataSources.fileNameOf(uri), Charsets.UTF_8).replace("+", "%20")
        return "http://127.0.0.1:${server.address.port}/$id/$name"
    }

    private fun serve(exchange: HttpExchange) {
        val id =
            exchange.requestURI.rawPath
                .trimStart('/')
                .substringBefore('/')
        val source = MediaDataSources.lookup("${MediaDataSources.SCHEME}://$id/")
        if (source == null) {
            exchange.sendResponseHeaders(HTTP_NOT_FOUND, -1)
            return
        }
        val size = source.size
        val range = exchange.requestHeaders.getFirst("Range")?.let { parseRange(it, size) }
        val start = range?.first ?: 0L
        val end = range?.last ?: (size - 1) // inclusive; -1 when the size is unknown
        exchange.responseHeaders.add("Content-Type", "application/octet-stream")
        if (size >= 0) exchange.responseHeaders.add("Accept-Ranges", "bytes")
        if (size >= 0 && start >= size) {
            exchange.responseHeaders.add("Content-Range", "bytes */$size")
            exchange.sendResponseHeaders(HTTP_RANGE_NOT_SATISFIABLE, -1)
            return
        }
        val length = if (size >= 0) end - start + 1 else 0L
        if (range != null && size >= 0) {
            exchange.responseHeaders.add("Content-Range", "bytes $start-$end/$size")
            exchange.sendResponseHeaders(HTTP_PARTIAL, length)
        } else {
            exchange.sendResponseHeaders(HTTP_OK, if (size >= 0) length else 0)
        }
        if (exchange.requestMethod.equals("HEAD", ignoreCase = true)) return
        try {
            copy(source, start, if (size >= 0) end + 1 else Long.MAX_VALUE, exchange)
        } catch (e: IOException) {
            // The engine closed the connection (a seek): nothing to report.
            logger.d { "data source $id: ${e.message}" }
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            // The app's source failed: the engine sees a truncated response and fails the source.
            logger.d { "data source $id failed: $e" }
        }
    }

    private fun copy(
        source: MediaDataSource,
        start: Long,
        endExclusive: Long,
        exchange: HttpExchange,
    ) {
        val buffer = ByteArray(BUFFER_SIZE)
        var position = start
        val out = exchange.responseBody
        while (position < endExclusive) {
            val want = minOf(buffer.size.toLong(), endExclusive - position).toInt()
            val n = runBlocking { source.read(position, buffer, 0, want) }
            if (n <= 0) break
            out.write(buffer, 0, n)
            position += n
        }
    }

    /** `bytes=a-b`, `bytes=a-` or `bytes=-n`, clamped to [size]; null when it cannot be honoured. */
    private fun parseRange(
        header: String,
        size: Long,
    ): LongRange? {
        val spec = header.removePrefix("bytes=").substringBefore(',').trim()
        val first = spec.substringBefore('-').toLongOrNull()
        val last = spec.substringAfter('-').toLongOrNull()
        return when {
            first != null && size < 0 -> first..Long.MAX_VALUE
            first != null -> first..minOf(last ?: (size - 1), size - 1)
            last != null && size >= 0 -> maxOf(0, size - last)..(size - 1)
            else -> null
        }
    }
}

private const val HTTP_OK = 200
private const val HTTP_PARTIAL = 206
private const val HTTP_NOT_FOUND = 404
private const val HTTP_RANGE_NOT_SATISFIABLE = 416
private const val BUFFER_SIZE = 64 * 1024
