package dev.nucleusframework.mediaplayer.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.nucleusframework.mediaplayer.MediaDownloads
import dev.nucleusframework.mediaplayer.offline.foldQuery
import dev.nucleusframework.mediaplayer.offline.isDashManifest
import dev.nucleusframework.mediaplayer.offline.isSmoothManifest
import dev.nucleusframework.mediaplayer.storedFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/**
 * Serves the stored streams of [MediaDownloads] over loopback HTTP (`/<id>/<name>`, byte ranges
 * included): Media Foundation's and AVFoundation's HLS sources read playlists over HTTP, not from
 * files, and a stored DASH or Smooth Streaming stream is a tree of names mirroring its URLs
 * (`/<id>/s/<host>/<path>`), the query of a request folded into its name as the download stored it.
 * Started on the first stored stream played.
 */
internal object OfflineServer {
    private val server: HttpServer by lazy {
        HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            executor =
                Executors.newCachedThreadPool { r -> Thread(r, "media-offline-server").apply { isDaemon = true } }
            createContext("/") { exchange -> exchange.use(::serve) }
            start()
        }
    }

    /** The URL of [name] in the stored media [id]. */
    fun urlOf(
        id: String,
        name: String,
    ): String = "http://127.0.0.1:${server.address.port}/$id/$name"

    private fun serve(exchange: HttpExchange) {
        val parts =
            exchange.requestURI.rawPath
                .trimStart('/')
                .split('/', limit = 2)
        val file =
            parts
                .takeIf { it.size == 2 && it[0].isNotEmpty() && it[0].all(Char::isLetterOrDigit) }
                ?.let {
                    storedFile(
                        MediaDownloads.directoryOfId(it[0]),
                        foldQuery(it[1], exchange.requestURI.rawQuery.orEmpty()),
                    )
                }?.takeIf { it.isFile }
        if (file == null) {
            exchange.sendResponseHeaders(NOT_FOUND, -1)
            return
        }
        val length = file.length()
        val range =
            exchange.requestHeaders
                .getFirst("Range")
                ?.let { Regex("bytes=(\\d+)-(\\d*)").find(it) }
        val from = range?.groupValues?.get(1)?.toLong() ?: 0L
        val to = (range?.groupValues?.get(2)?.toLongOrNull() ?: (length - 1)).coerceAtMost(length - 1)
        exchange.responseHeaders.add("Content-Type", contentTypeOf(parts[1]))
        exchange.responseHeaders.add("Accept-Ranges", "bytes")
        if (range != null) {
            exchange.responseHeaders.add("Content-Range", "bytes $from-$to/$length")
            exchange.sendResponseHeaders(PARTIAL, to - from + 1)
        } else {
            exchange.sendResponseHeaders(OK, length)
        }
        file.inputStream().use { input ->
            input.skip(from)
            var left = to - from + 1
            val buffer = ByteArray(BUFFER)
            while (left > 0) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (n <= 0) break
                exchange.responseBody.write(buffer, 0, n)
                left -= n
            }
        }
    }

    private fun contentTypeOf(name: String): String =
        when {
            name.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
            isDashManifest(name) -> "application/dash+xml"
            isSmoothManifest(name) -> "application/vnd.ms-sstr+xml"
            name.endsWith(".vtt") -> "text/vtt"
            else -> "application/octet-stream"
        }

    private const val OK = 200
    private const val PARTIAL = 206
    private const val NOT_FOUND = 404
    private const val BUFFER = 64 * 1024
}
