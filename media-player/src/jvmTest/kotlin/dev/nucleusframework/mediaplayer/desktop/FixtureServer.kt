package dev.nucleusframework.mediaplayer.desktop

import com.sun.net.httpserver.HttpServer
import dev.nucleusframework.mediaplayer.conformance.AUTH_HEADER
import dev.nucleusframework.mediaplayer.conformance.AUTH_PREFIX
import dev.nucleusframework.mediaplayer.conformance.AUTH_TOKEN
import dev.nucleusframework.mediaplayer.conformance.fixtureFileFor
import dev.nucleusframework.mediaplayer.conformance.fixtureMimeType
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/**
 * Serves `media-player/fixtures/` over loopback HTTP with byte ranges (engines seek with them),
 * and 404 for anything else. [stallAfterBytes] makes every response stop sending past that many
 * bytes and hold the connection, for the buffering scenarios.
 */
internal class FixtureServer(
    private val root: File,
) : AutoCloseable {
    @Volatile var stallAfterBytes: Long = Long.MAX_VALUE

    /** Every request answered 503 while true (the offline scenarios). */
    @Volatile var offline: Boolean = false

    private val server: HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            executor = Executors.newCachedThreadPool { r -> Thread(r, "fixture-http").apply { isDaemon = true } }
            createContext("/") { ex ->
                ex.use {
                    if (offline) {
                        ex.sendResponseHeaders(UNAVAILABLE, -1)
                        return@use
                    }
                    val path = ex.requestURI.path.trimStart('/')
                    // /auth/<fixture>: served only with the conformance header (headers-* scenarios).
                    if (path.startsWith(AUTH_PREFIX) && ex.requestHeaders.getFirst(AUTH_HEADER) != AUTH_TOKEN) {
                        ex.sendResponseHeaders(403, -1)
                        return@use
                    }
                    val name = path.removePrefix(AUTH_PREFIX)
                    val target = ex.requestURI.rawQuery?.let { "$name?$it" } ?: name
                    val file =
                        File(root, fixtureFileFor(target)).takeIf {
                            name.isNotEmpty() &&
                                !name.contains("..") &&
                                it.isFile
                        }
                    if (file == null) {
                        ex.sendResponseHeaders(404, -1)
                        return@use
                    }
                    val length = file.length()
                    val range = ex.requestHeaders.getFirst("Range")?.let(::parseRange)
                    val (from, to) =
                        range?.let { (a, b) -> a to (b ?: (length - 1)).coerceAtMost(length - 1) }
                            ?: (0L to length - 1)
                    ex.responseHeaders.add("Content-Type", fixtureMimeType(name))
                    ex.responseHeaders.add("Accept-Ranges", "bytes")
                    if (range != null) {
                        ex.responseHeaders.add("Content-Range", "bytes $from-$to/$length")
                        ex.sendResponseHeaders(206, to - from + 1)
                    } else {
                        ex.sendResponseHeaders(200, length)
                    }
                    file.inputStream().use { input ->
                        input.skip(from)
                        var left = to - from + 1
                        var sent = 0L
                        val buf = ByteArray(16 * 1024)
                        while (left > 0) {
                            if (sent >= stallAfterBytes) {
                                Thread.sleep(STALL_MS)
                                return@use
                            }
                            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                            if (n <= 0) break
                            ex.responseBody.write(buf, 0, n)
                            left -= n
                            sent += n
                        }
                    }
                }
            }
            start()
        }

    val baseUrl: String = "http://127.0.0.1:${server.address.port}"

    private fun parseRange(header: String): Pair<Long, Long?>? {
        val m = Regex("bytes=(\\d+)-(\\d*)").find(header) ?: return null
        return m.groupValues[1].toLong() to m.groupValues[2].toLongOrNull()
    }

    override fun close() = server.stop(0)

    private companion object {
        const val STALL_MS = 60_000L
        const val UNAVAILABLE = 503
    }
}
