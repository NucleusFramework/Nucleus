@file:OptIn(ExperimentalForeignApi::class)

package dev.nucleusframework.mediaplayer.ios

import dev.nucleusframework.mediaplayer.MediaDownloads
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.posix.AF_INET
import platform.posix.QOS_CLASS_UTILITY
import platform.posix.SEEK_SET
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_NOSIGPIPE
import platform.posix.SO_REUSEADDR
import platform.posix.accept
import platform.posix.bind
import platform.posix.close
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseeko
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.recv
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar

/**
 * Serves the stored HLS streams of [MediaDownloads] over loopback HTTP (`/<id>/<name>`, byte
 * ranges included): AVPlayer opens no playlist from a file. One accept loop, one connection per
 * request (closed after its response), each on a GCD worker; started on the first stored stream
 * played.
 */
internal object IosOfflineServer {
    private val port: Int by lazy { start() }

    /** The URL of [name] in the stored media [id]. */
    fun urlOf(
        id: String,
        name: String,
    ): String = "http://127.0.0.1:$port/$id/$name"

    private fun start(): Int =
        memScoped {
            val fd = socket(AF_INET, SOCK_STREAM, 0)
            check(fd >= 0) { "socket failed" }
            val one = alloc<IntVar>().apply { value = 1 }
            setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, one.ptr, sizeOf<IntVar>().convert())
            val address = alloc<sockaddr_in>()
            address.sin_len = sizeOf<sockaddr_in>().convert()
            address.sin_family = AF_INET.convert()
            address.sin_port = 0u
            address.sin_addr.s_addr = LOOPBACK
            check(bind(fd, address.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) == 0) { "bind failed" }
            check(listen(fd, BACKLOG) == 0) { "listen failed" }
            val length = alloc<socklen_tVar>().apply { value = sizeOf<sockaddr_in>().convert() }
            getsockname(fd, address.ptr.reinterpret(), length.ptr)
            val p = address.sin_port.toInt()
            val bound = swapBytes(p) // network byte order
            dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY.convert(), 0u)) { acceptLoop(fd) }
            bound
        }

    private fun acceptLoop(fd: Int) {
        while (true) {
            val client = accept(fd, null, null)
            if (client < 0) continue
            memScoped {
                // A client that hangs up mid-response must not kill the app with SIGPIPE.
                val one = alloc<IntVar>().apply { value = 1 }
                setsockopt(client, SOL_SOCKET, SO_NOSIGPIPE, one.ptr, sizeOf<IntVar>().convert())
            }
            dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY.convert(), 0u)) {
                try {
                    serve(client)
                } finally {
                    close(client)
                }
            }
        }
    }

    private fun serve(client: Int) {
        val head = readHead(client) ?: return
        val lines = head.split("\r\n")
        val parts = lines.first().split(' ')
        if (parts.size < 2) return
        val method = parts[0]
        val path = parts[1].substringBefore('?').trimStart('/').split('/', limit = 2)
        val file =
            path
                .takeIf { it.size == 2 && it.none { p -> p.contains("..") } }
                ?.let { MediaDownloads.directoryOfId(it[0]) + "/" + it[1] }
                ?.takeIf { NSFileManager.defaultManager.fileExistsAtPath(it) }
        if (file == null) {
            write(
                client,
                "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray(),
            )
            return
        }
        val length =
            (NSFileManager.defaultManager.attributesOfItemAtPath(file, null)?.get(NSFileSize) as? Number)?.toLong()
                ?: 0L
        val range =
            lines
                .firstOrNull { it.startsWith("range:", ignoreCase = true) }
                ?.let { Regex("bytes=(\\d+)-(\\d*)").find(it) }
        val from = range?.groupValues?.get(1)?.toLong() ?: 0L
        val to = (range?.groupValues?.get(2)?.toLongOrNull() ?: (length - 1)).coerceAtMost(length - 1)
        val type = if (file.endsWith(".m3u8")) "application/vnd.apple.mpegurl" else "application/octet-stream"
        val status = if (range != null) "206 Partial Content" else "200 OK"
        val header =
            buildString {
                append("HTTP/1.1 $status\r\n")
                append("Content-Type: $type\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
                append("Content-Length: ${(to - from + 1).coerceAtLeast(0)}\r\n")
                if (range != null) append("Content-Range: bytes $from-$to/$length\r\n")
                append("\r\n")
            }
        if (!write(client, header.encodeToByteArray()) || method == "HEAD") return
        val stream = fopen(file, "rb") ?: return
        try {
            fseeko(stream, from, SEEK_SET)
            var left = to - from + 1
            val buffer = ByteArray(BUFFER)
            while (left > 0) {
                val n =
                    buffer.usePinned {
                        fread(it.addressOf(0), 1u, minOf(BUFFER.toLong(), left).convert(), stream).toInt()
                    }
                if (n <= 0 || !write(client, buffer, n)) break
                left -= n
            }
        } finally {
            fclose(stream)
        }
    }

    // The request line and headers, up to the blank line.
    private fun readHead(client: Int): String? =
        memScoped {
            val buffer = allocArray<ByteVar>(MAX_HEAD)
            var size = 0
            while (size < MAX_HEAD) {
                val n = recv(client, buffer.plus(size.toLong()), (MAX_HEAD - size).toULong(), 0).toInt()
                if (n <= 0) return null
                size += n
                val text = buffer.readBytes(size).decodeToString()
                if ("\r\n\r\n" in text) return text.substringBefore("\r\n\r\n")
            }
            null
        }

    private fun write(
        client: Int,
        bytes: ByteArray,
        count: Int = bytes.size,
    ): Boolean {
        var sent = 0
        bytes.usePinned { pinned ->
            while (sent < count) {
                val n = send(client, pinned.addressOf(sent), (count - sent).convert(), 0).toInt()
                if (n <= 0) return false
                sent += n
            }
        }
        return true
    }

    @Suppress("MagicNumber") // the two bytes of a port
    private fun swapBytes(port: Int): Int = ((port and 0xFF) shl 8) or (port shr 8 and 0xFF)

    private const val BACKLOG = 16

    /** 127.0.0.1 in network byte order (the simulator and devices are little-endian). */
    private const val LOOPBACK = 0x0100007Fu
    private const val MAX_HEAD = 16 * 1024
    private const val BUFFER = 64 * 1024
}
