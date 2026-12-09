@file:Suppress("MagicNumber")

package dev.nucleusframework.mediaplayer.desktop

import dev.nucleusframework.mediaplayer.MediaDownloads
import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.RandomAccessSource
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.demuxed.DemuxedContainers
import dev.nucleusframework.mediaplayer.engine.demuxed.SourceException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI

/** The bytes of the JVM's media items for [dev.nucleusframework.mediaplayer.engine.demuxed.DemuxedPlaybackSession]. */
internal object DemuxedSources {
    /** Opens [item]: a stored download, a local file or an HTTP(S) URL. Blocking; throws [SourceException]. */
    fun open(item: MediaItem): RandomAccessSource {
        val uri = toEngineUri(MediaDownloads.storedUri(item.uri) ?: item.uri)
        return if (uri.startsWith("http://", true) || uri.startsWith("https://", true)) {
            HttpSource(uri, item.headers).also { it.open() }
        } else {
            val file = File(uri)
            if (!file.isFile) throw SourceException(SessionErrorKind.Source, "No such file: $uri")
            FileSource(file)
        }
    }

    /** Whether [item] is one of [DemuxedContainers], by its extension or, for a local file, its first bytes. */
    fun routes(item: MediaItem): Boolean {
        val uri = MediaDownloads.storedUri(item.uri) ?: item.uri
        if (DemuxedContainers.hasExtension(uri)) return true
        if (uri.startsWith("http://", true) || uri.startsWith("https://", true)) return false
        val file = runCatching { File(toEngineUri(uri)) }.getOrNull() ?: return false
        if (!file.isFile) return false
        val head = ByteArray(DemuxedContainers.MAGIC_LENGTH)
        val n = runCatching { file.inputStream().use { it.readNBytes(head, 0, head.size) } }.getOrDefault(0)
        return n == head.size && DemuxedContainers.hasMagic(head)
    }
}

private class FileSource(
    file: File,
) : RandomAccessSource {
    private val raf = RandomAccessFile(file, "r")
    override val length: Long = raf.length()

    @Synchronized
    override fun read(
        position: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (position >= this.length) return C.RESULT_END_OF_INPUT
        raf.seek(position)
        val n = raf.read(buffer, offset, length)
        return if (n < 0) C.RESULT_END_OF_INPUT else n
    }

    override fun close() = raf.close()
}

/**
 * HTTP(S) with range requests: one response streamed while reads follow each other, a new ranged
 * request when they jump (the demuxer's seeks).
 */
private class HttpSource(
    private val url: String,
    private val headers: Map<String, String>,
) : RandomAccessSource {
    override var length: Long = C.LENGTH_UNSET
        private set

    private var stream: InputStream? = null
    private var connection: HttpURLConnection? = null
    private var streamPosition = -1L

    @Volatile private var closed = false

    fun open() = connect(0)

    @Suppress("ThrowsCount")
    private fun connect(position: Long) {
        disconnect()
        if (closed) throw IOException("closed")
        val c =
            try {
                (URI(url).toURL().openConnection() as HttpURLConnection).apply {
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                    headers.forEach { (k, v) -> setRequestProperty(k, v) }
                    if (position > 0) setRequestProperty("Range", "bytes=$position-")
                }
            } catch (e: IllegalArgumentException) {
                throw SourceException(SessionErrorKind.Source, "Bad URL: $url", e)
            }
        val code =
            try {
                c.responseCode
            } catch (e: IOException) {
                c.disconnect()
                throw SourceException(SessionErrorKind.Network, "Cannot reach $url: ${e.message}", e)
            }
        if (code !in 200..299) {
            c.disconnect()
            throw SourceException(SessionErrorKind.Source, "HTTP $code for $url")
        }
        if (position > 0 && code != HttpURLConnection.HTTP_PARTIAL) {
            c.disconnect()
            throw SourceException(SessionErrorKind.Source, "$url does not serve byte ranges")
        }
        if (position == 0L) length = c.contentLengthLong.takeIf { it >= 0 } ?: C.LENGTH_UNSET
        connection = c
        stream = c.inputStream
        streamPosition = position
    }

    @Synchronized
    override fun read(
        position: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (this.length >= 0 && position >= this.length) return C.RESULT_END_OF_INPUT
        if (stream == null || position != streamPosition) {
            val ahead = position - streamPosition
            if (stream != null && ahead in 1..SKIP_LIMIT) {
                stream!!.skipNBytes(ahead)
                streamPosition = position
            } else {
                connect(position)
            }
        }
        val n = stream!!.read(buffer, offset, length)
        if (n < 0) return C.RESULT_END_OF_INPUT
        streamPosition += n
        return n
    }

    private fun disconnect() {
        runCatching { stream?.close() }
        connection?.disconnect()
        stream = null
        connection = null
    }

    override fun close() {
        closed = true
        // Unblocks a read in progress on another thread.
        connection?.disconnect()
        synchronized(this) { disconnect() }
    }

    companion object {
        private const val TIMEOUT_MS = 15_000
        private const val SKIP_LIMIT = 256L * 1024
    }
}
