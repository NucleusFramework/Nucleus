package dev.nucleusframework.mediaplayer.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.nucleusframework.mediaplayer.MediaDownloads
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/**
 * Serves the stored HLS streams of [MediaDownloads] over loopback HTTP (`/<id>/<name>`, byte
 * ranges included): Media Foundation's and AVFoundation's HLS sources read playlists over HTTP,
 * not from files. Started on the first stored stream played.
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
            exchange.requestURI.path
                .trimStart('/')
                .split('/', limit = 2)
        val file =
            parts
                .takeIf { it.size == 2 && it.none { p -> p.contains("..") || p.contains('\\') } }
                ?.let { File(MediaDownloads.directoryOfId(it[0]), it[1]) }
                ?.takeIf { it.isFile }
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
        exchange.responseHeaders.add(
            "Content-Type",
            if (file.name.endsWith(".m3u8")) "application/vnd.apple.mpegurl" else "application/octet-stream",
        )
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

    private const val OK = 200
    private const val PARTIAL = 206
    private const val NOT_FOUND = 404
    private const val BUFFER = 64 * 1024
}
