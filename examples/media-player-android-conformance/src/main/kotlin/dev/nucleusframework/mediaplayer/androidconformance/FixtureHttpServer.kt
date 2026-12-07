package dev.nucleusframework.mediaplayer.androidconformance

import android.net.Uri
import dev.nucleusframework.mediaplayer.conformance.AUTH_HEADER
import dev.nucleusframework.mediaplayer.conformance.AUTH_PREFIX
import dev.nucleusframework.mediaplayer.conformance.AUTH_TOKEN
import dev.nucleusframework.mediaplayer.conformance.fixtureFileFor
import dev.nucleusframework.mediaplayer.conformance.fixtureMimeType
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** Serves the fixtures over loopback HTTP with byte ranges; 404 for anything else. */
internal class FixtureHttpServer(
    private val root: File,
) : AutoCloseable {
    private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val baseUrl: String = "http://127.0.0.1:${socket.localPort}"

    /** Every request answered 503 while true (the offline scenarios). */
    @Volatile var offline: Boolean = false

    init {
        thread(isDaemon = true, name = "fixture-http") {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { client.use(::serve) }
            }
        }
    }

    private fun serve(client: Socket) {
        val reader = client.getInputStream().bufferedReader()
        val request = reader.readLine() ?: return
        if (offline) {
            client.getOutputStream().write(
                "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(),
            )
            return
        }
        var range: String? = null
        var token: String? = null
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            if (line.startsWith("Range:", ignoreCase = true)) range = line.substringAfter(':').trim()
            if (line.startsWith("$AUTH_HEADER:", ignoreCase = true)) token = line.substringAfter(':').trim()
        }
        val path =
            request
                .split(' ')
                .getOrNull(1)
                ?.trimStart('/')
                .orEmpty()
        // /auth/<fixture>: served only with the conformance header (the headers-* scenarios).
        val name = path.removePrefix(AUTH_PREFIX)
        if (path.startsWith(AUTH_PREFIX) && token != AUTH_TOKEN) {
            client.getOutputStream().write(
                "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(),
            )
            return
        }
        val fileName = Uri.decode(fixtureFileFor(name))
        val file = File(root, fileName).takeIf { fileName.isNotEmpty() && !fileName.contains("..") && it.isFile }
        val out = client.getOutputStream()
        if (file == null) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        val length = file.length()
        val m = range?.let { Regex("bytes=(\\d+)-(\\d*)").find(it) }
        val from = m?.groupValues?.get(1)?.toLong() ?: 0L
        val to = (m?.groupValues?.get(2)?.toLongOrNull() ?: (length - 1)).coerceAtMost(length - 1)
        val type = fixtureMimeType(name)
        val status = if (m != null) "206 Partial Content" else "200 OK"
        val header =
            buildString {
                append("HTTP/1.1 $status\r\nContent-Type: $type\r\nAccept-Ranges: bytes\r\n")
                if (m != null) append("Content-Range: bytes $from-$to/$length\r\n")
                append("Content-Length: ${to - from + 1}\r\nConnection: close\r\n\r\n")
            }
        out.write(header.toByteArray())
        file.inputStream().use { input ->
            input.skip(from)
            var left = to - from + 1
            val buf = ByteArray(16 * 1024)
            while (left > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n <= 0) break
                out.write(buf, 0, n)
                left -= n
            }
        }
        out.flush()
    }

    override fun close() = socket.close()
}
