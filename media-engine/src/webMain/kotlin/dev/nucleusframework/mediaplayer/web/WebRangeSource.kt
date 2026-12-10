package dev.nucleusframework.mediaplayer.web

import dev.nucleusframework.mediaplayer.MediaDataSource
import dev.nucleusframework.mediaplayer.demux.C
import dev.nucleusframework.mediaplayer.demux.RandomAccessSource
import dev.nucleusframework.mediaplayer.engine.BandwidthMeter
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.time.TimeSource

/** A read of [position] found no bytes there yet: [WebRangeSource.ensure] it, then read again. */
internal class NeedDataException(
    val position: Long,
) : RuntimeException("bytes at $position are not loaded yet")

/** The HTTP request for the media failed. */
internal class FetchException(
    val status: Int,
) : RuntimeException(if (status > 0) "HTTP $status" else "the server cannot be reached")

/**
 * The bytes of [url], fetched by HTTP range in [CHUNK] pieces and kept in memory, for the
 * demuxer, which reads synchronously: [read] throws [NeedDataException] where nothing is loaded,
 * and the caller suspends on [ensure] before reading on. A server answering without ranges (and a
 * `blob:` URL) gives the whole body at once.
 */
internal class WebRangeSource(
    private val url: String,
    headers: Map<String, String>,
    /** The app's source behind a `nucleus-data://` [url], read instead of fetched. */
    private val dataSource: MediaDataSource? = null,
) : RandomAccessSource {
    /** What the HTTP fetches cost (not an app's [dataSource]). */
    override val meter: BandwidthMeter = BandwidthMeter()

    private val headerLines = headers.entries.joinToString("\n") { "${it.key}\t${it.value}" }
    private val chunks = HashMap<Long, ByteArray>()
    private var whole: ByteArray? = null

    override var length: Long = C.LENGTH_UNSET
        private set

    /** Where the last read ended: the demuxer reads on from there. */
    var readEnd: Long = 0
        private set

    override fun read(
        position: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        val size = this.length
        if (size >= 0 && position >= size) return C.RESULT_END_OF_INPUT
        if (length == 0) return 0
        val bytes: ByteArray
        val start: Int
        val all = whole
        if (all != null) {
            bytes = all
            start = position.toInt()
        } else {
            val index = position / CHUNK
            bytes = chunks[index] ?: throw NeedDataException(position)
            start = (position - index * CHUNK).toInt()
            if (start >= bytes.size) throw NeedDataException(position)
        }
        val n = minOf(length, bytes.size - start)
        bytes.copyInto(buffer, offset, start, start + n)
        readEnd = position + n
        return n
    }

    /** Loads [size] bytes from [position] (clipped to the end), in one request at most. */
    suspend fun ensure(
        position: Long,
        size: Long = WINDOW,
    ) {
        if (whole != null) return
        val total = length
        val end = (if (total >= 0) minOf(total, position + size) else position + size) - 1
        var first = position / CHUNK
        val last = end / CHUNK
        while (first <= last && first in chunks) first++
        if (first > last) return
        var upTo = first
        while (upTo < last && (upTo + 1) !in chunks) upTo++
        if (dataSource !=
            null
        ) {
            readData(dataSource, first * CHUNK, (upTo + 1) * CHUNK)
        } else {
            fetch(
                first * CHUNK,
                (upTo + 1) * CHUNK - 1,
            )
        }
        evict(position)
    }

    private suspend fun readData(
        source: MediaDataSource,
        start: Long,
        endExclusive: Long,
    ) {
        val size = source.size
        if (size >= 0) length = size
        val end = if (size >= 0) minOf(size, endExclusive) else endExclusive
        val bytes = ByteArray((end - start).toInt().coerceAtLeast(0))
        var done = 0
        while (done < bytes.size) {
            val n = source.read(start + done, bytes, done, bytes.size - done)
            if (n <= 0) break
            done += n
        }
        if (done < bytes.size && size < 0) length = start + done // the end of an unsized source
        store(start, if (done == bytes.size) bytes else bytes.copyOf(done))
    }

    private suspend fun fetch(
        start: Long,
        end: Long,
    ) {
        val started = TimeSource.Monotonic.markNow()
        val (body, status, total) =
            suspendCancellableCoroutine { cont ->
                fetchRange(url, headerLines, start.toDouble(), end.toDouble()) { body, status, total ->
                    if (cont.isActive) cont.resume(Triple(body, status, total))
                }
            }
        if (body == null) throw FetchException(status)
        val bytes = ByteArray(body.length) { body[it].code.toByte() }
        meter.onTransfer(bytes.size.toLong(), started.elapsedNow().inWholeMicroseconds)
        if (status != PARTIAL) {
            whole = bytes
            chunks.clear()
            length = bytes.size.toLong()
            return
        }
        if (total >= 0) length = total.toLong()
        store(start, bytes)
    }

    private fun store(
        start: Long,
        bytes: ByteArray,
    ) {
        var at = 0
        var index = start / CHUNK
        while (at < bytes.size) {
            val n = minOf(CHUNK.toInt(), bytes.size - at)
            chunks[index++] = bytes.copyOfRange(at, at + n)
            at += n
        }
    }

    /** Keeps the [MAX_CHUNKS] chunks nearest [position]. */
    private fun evict(position: Long) {
        if (chunks.size <= MAX_CHUNKS) return
        val here = position / CHUNK
        chunks.keys
            .sortedByDescending { if (it >= here) it - here else (here - it) * 2 }
            .take(chunks.size - MAX_CHUNKS)
            .forEach { chunks.remove(it) }
    }

    override fun close() {
        chunks.clear()
        whole = null
    }

    internal companion object {
        const val CHUNK: Long = 1L shl 20

        /** What is loaded ahead of each read: more than any one sample. */
        const val WINDOW: Long = 6L shl 20
        private const val MAX_CHUNKS = 48
        private const val PARTIAL = 206
    }
}
