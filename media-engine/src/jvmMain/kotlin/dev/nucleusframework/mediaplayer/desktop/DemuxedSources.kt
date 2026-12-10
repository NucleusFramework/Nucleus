@file:Suppress("MagicNumber")

package dev.nucleusframework.mediaplayer.desktop

import dev.nucleusframework.mediaplayer.MediaDataSource
import dev.nucleusframework.mediaplayer.MediaDataSources
import dev.nucleusframework.mediaplayer.MediaDownloads
import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.RandomAccessSource
import dev.nucleusframework.mediaplayer.engine.BandwidthMeter
import dev.nucleusframework.mediaplayer.engine.SessionErrorKind
import dev.nucleusframework.mediaplayer.engine.demuxed.DemuxedContainers
import dev.nucleusframework.mediaplayer.engine.demuxed.SourceException
import kotlinx.coroutines.runBlocking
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
        if (MediaDataSources.isDataUri(item.uri)) {
            val source =
                MediaDataSources.lookup(item.uri)
                    ?: throw SourceException(SessionErrorKind.Source, "No data source registered for ${item.uri}")
            return DataSourceAdapter(source)
        }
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
        if (MediaDataSources.isDataUri(uri)) {
            // An app source named without a known extension: its first bytes tell.
            val source = MediaDataSources.lookup(uri) ?: return false
            val head = ByteArray(DemuxedContainers.MAGIC_LENGTH)
            val n = runCatching { DataSourceAdapter(source).readFully(head) }.getOrDefault(0)
            return n == head.size && DemuxedContainers.hasMagic(head)
        }
        if (uri.startsWith("http://", true) || uri.startsWith("https://", true)) return false
        val file = runCatching { File(toEngineUri(uri)) }.getOrNull() ?: return false
        if (!file.isFile) return false
        val head = ByteArray(DemuxedContainers.MAGIC_LENGTH)
        val n = runCatching { file.inputStream().use { it.readNBytes(head, 0, head.size) } }.getOrDefault(0)
        return n == head.size && DemuxedContainers.hasMagic(head)
    }
}

/**
 * An app's [MediaDataSource] read the demuxer's blocking way: the reader runs on its own thread,
 * so blocking on the source's suspending read costs nothing else. Closing it does not close the
 * source, which the app owns until it unregisters it.
 */
private class DataSourceAdapter(
    private val source: MediaDataSource,
) : RandomAccessSource {
    override val length: Long get() = source.size.takeIf { it >= 0 } ?: C.LENGTH_UNSET

    override fun read(
        position: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (this.length >= 0 && position >= this.length) return C.RESULT_END_OF_INPUT
        val n =
            try {
                runBlocking { source.read(position, buffer, offset, length) }
            } catch (e: IOException) {
                throw SourceException(SessionErrorKind.Source, "Data source failed: ${e.message}", e)
            }
        return if (n <= 0) C.RESULT_END_OF_INPUT else n
    }

    fun readFully(buffer: ByteArray): Int {
        var done = 0
        while (done < buffer.size) {
            val n = read(done.toLong(), buffer, done, buffer.size - done)
            if (n <= 0) break
            done += n
        }
        return done
    }

    override fun close() = Unit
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

    override val meter = BandwidthMeter()
    private var pendingBytes = 0L
    private var pendingNanos = 0L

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
        val started = System.nanoTime()
        val n = stream!!.read(buffer, offset, length)
        if (n < 0) return C.RESULT_END_OF_INPUT
        streamPosition += n
        meter(n, System.nanoTime() - started)
        return n
    }

    /**
     * Counts [bytes] at once and times them for the estimate: reads add up until they make a
     * transfer long enough to measure (the time spent waiting in reads only, not between them).
     */
    private fun meter(
        bytes: Int,
        nanos: Long,
    ) {
        meter.onBytes(bytes.toLong())
        pendingBytes += bytes
        pendingNanos += nanos
        if (pendingBytes >= TRANSFER_BYTES || pendingNanos >= TRANSFER_NANOS) {
            meter.onTransfer(pendingBytes, pendingNanos / NANOS_PER_US, counted = true)
            pendingBytes = 0
            pendingNanos = 0
        }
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
        private const val TRANSFER_BYTES = 64L * 1024
        private const val TRANSFER_NANOS = 100_000_000L
        private const val NANOS_PER_US = 1_000L
    }
}
