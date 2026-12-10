package dev.nucleusframework.mediaplayer.android

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import dev.nucleusframework.mediaplayer.MediaDataSource
import dev.nucleusframework.mediaplayer.MediaDataSources
import dev.nucleusframework.mediaplayer.engine.BandwidthMeter
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.IdentityHashMap

/**
 * [upstream]'s data sources, except for `nucleus-data://` URIs, read from the app's
 * [MediaDataSource]. Outside any cache: a registration id is only unique within the process.
 */
@UnstableApi
internal class AppDataSourceFactory(
    private val upstream: DataSource.Factory,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = RoutingDataSource(upstream.createDataSource())
}

@UnstableApi
private class RoutingDataSource(
    private val upstream: DataSource,
) : DataSource {
    private var current: DataSource? = null
    private val listeners = ArrayList<TransferListener>()

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
        listeners += transferListener
    }

    override fun open(dataSpec: DataSpec): Long {
        val source =
            if (dataSpec.uri.scheme == MediaDataSources.SCHEME) {
                AppDataSource().also { s -> listeners.forEach(s::addTransferListener) }
            } else {
                upstream
            }
        current = source
        return source.open(dataSpec)
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int = checkNotNull(current).read(buffer, offset, length)

    override fun getUri(): Uri? = current?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = current?.responseHeaders ?: emptyMap()

    override fun close() {
        try {
            current?.close()
        } finally {
            current = null
        }
    }
}

/** One open of an app's [MediaDataSource], from the spec's position; reads block ExoPlayer's loader thread. */
@UnstableApi
private class AppDataSource : BaseDataSource(false) {
    private var source: MediaDataSource? = null
    private var spec: DataSpec? = null
    private var position = 0L
    private var remaining = 0L

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val s =
            MediaDataSources.lookup(dataSpec.uri.toString())
                ?: throw DataSourceException(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        val size = s.size
        if (size >= 0 && dataSpec.position > size) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        source = s
        spec = dataSpec
        position = dataSpec.position
        remaining =
            when {
                dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
                size >= 0 -> size - dataSpec.position
                else -> C.LENGTH_UNSET.toLong()
            }
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val s = source ?: throw IOException("not open")
        val want = if (remaining > 0) minOf(remaining, length.toLong()).toInt() else length
        val n =
            try {
                runBlocking { s.read(position, buffer, offset, want) }
            } catch (e: IOException) {
                throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
            }
        if (n <= 0) return C.RESULT_END_OF_INPUT
        position += n
        if (remaining > 0) remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = spec?.uri

    override fun close() {
        if (source != null) {
            source = null
            transferEnded()
        }
        spec = null
    }
}

/**
 * Feeds a [BandwidthMeter] from the HTTP data sources: every byte counts at once, and reads add
 * up into transfers long enough to time (Media3's own meter only samples whole transfers, which a
 * progressive download makes one long one).
 */
@UnstableApi
internal class MeteringTransferListener(
    private val meter: BandwidthMeter,
) : TransferListener {
    private class Transfer(
        var since: Long,
        var bytes: Long = 0,
    )

    private val transfers = IdentityHashMap<DataSource, Transfer>()

    override fun onTransferInitializing(
        source: DataSource,
        dataSpec: DataSpec,
        isNetwork: Boolean,
    ) = Unit

    override fun onTransferStart(
        source: DataSource,
        dataSpec: DataSpec,
        isNetwork: Boolean,
    ) {
        if (isNetwork) synchronized(transfers) { transfers[source] = Transfer(nowNanos()) }
    }

    override fun onBytesTransferred(
        source: DataSource,
        dataSpec: DataSpec,
        isNetwork: Boolean,
        bytesTransferred: Int,
    ) {
        if (!isNetwork) return
        meter.onBytes(bytesTransferred.toLong())
        synchronized(transfers) {
            val t = transfers[source] ?: return
            t.bytes += bytesTransferred
            val now = nowNanos()
            if (t.bytes >= SAMPLE_BYTES || now - t.since >= SAMPLE_NANOS) flush(t, now)
        }
    }

    override fun onTransferEnd(
        source: DataSource,
        dataSpec: DataSpec,
        isNetwork: Boolean,
    ) {
        if (!isNetwork) return
        synchronized(transfers) { transfers.remove(source)?.let { flush(it, nowNanos()) } }
    }

    private fun flush(
        t: Transfer,
        now: Long,
    ) {
        meter.onTransfer(t.bytes, (now - t.since) / NANOS_PER_US, counted = true)
        t.bytes = 0
        t.since = now
    }

    private fun nowNanos() = android.os.SystemClock.elapsedRealtimeNanos()

    private companion object {
        const val SAMPLE_BYTES = 64L * 1024
        const val SAMPLE_NANOS = 100_000_000L
        const val NANOS_PER_US = 1_000L
    }
}
