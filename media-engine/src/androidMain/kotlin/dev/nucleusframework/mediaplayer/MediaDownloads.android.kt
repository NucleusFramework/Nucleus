@file:OptIn(UnstableApi::class)

package dev.nucleusframework.mediaplayer

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.scheduler.Requirements
import com.kdroid.androidcontextprovider.ContextProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Android: Media3's `DownloadManager`, into a cache of its own that nothing evicts. A player whose
 * URI is stored reads it through that cache ([storedSourceFactory]); HLS, DASH and Smooth
 * Streaming are downloaded whole by their modules' downloaders (every variant and rendition).
 */
public actual object MediaDownloads {
    private val state = MutableStateFlow<List<MediaDownload>>(emptyList())
    public actual val downloads: StateFlow<List<MediaDownload>>
        get() {
            // The first read creates the manager, which lists the downloads of earlier runs.
            if (!started) {
                started = true
                managerOnMain {}
            }
            return state
        }

    @Volatile private var started = false

    private val main = Handler(Looper.getMainLooper())

    // The headers of each download, by the origin its requests go to (segments included).
    private val headersByOrigin = ConcurrentHashMap<String, Map<String, String>>()

    private val context: Context get() = ContextProvider.getContext().applicationContext
    private val database by lazy { StandaloneDatabaseProvider(context) }

    /** The downloads' cache, read by the sessions of stored URIs. */
    internal val cache: SimpleCache by lazy {
        SimpleCache(File(context.filesDir, "nucleus_media_downloads"), NoOpCacheEvictor(), database)
    }

    private val upstream: DataSource.Factory by lazy {
        ResolvingDataSource.Factory(DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)) { spec ->
            headersByOrigin[originOf(spec.uri.toString())]?.let(spec::withAdditionalHeaders) ?: spec
        }
    }

    // Created on the main thread, which then receives its callbacks.
    private var manager: DownloadManager? = null

    private fun managerOnMain(block: (DownloadManager) -> Unit) {
        val run = {
            val m =
                manager ?: DownloadManager(context, database, cache, upstream, Executors.newFixedThreadPool(2)).also {
                    // Local servers and any network: the app decides when to download.
                    it.requirements = Requirements(0)
                    // A DownloadManager starts paused (its DownloadService resumes it): no service here.
                    it.resumeDownloads()
                    it.addListener(
                        object : DownloadManager.Listener {
                            override fun onDownloadChanged(
                                downloadManager: DownloadManager,
                                download: Download,
                                finalException: Exception?,
                            ) = publish()

                            override fun onDownloadRemoved(
                                downloadManager: DownloadManager,
                                download: Download,
                            ) = publish()

                            override fun onInitialized(downloadManager: DownloadManager) = publish()
                        },
                    )
                    manager = it
                }
            block(m)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run() else main.post(run)
    }

    /** Starts downloading [uri] with [headers]: see the common declaration. */
    public actual fun download(
        uri: String,
        headers: Map<String, String>,
    ) {
        if (headers.isNotEmpty()) headersByOrigin[originOf(uri)] = headers
        managerOnMain { m ->
            val existing = state.value.firstOrNull { it.uri == uri }
            if (existing != null && existing.state != DownloadState.FAILED) return@managerOnMain
            if (existing != null) m.removeDownload(uri)
            m.addDownload(DownloadRequest.Builder(uri, Uri.parse(uri)).setMimeType(mimeTypeOf(uri)).build())
            publish()
        }
    }

    /** Stops and deletes [uri]'s download: see the common declaration. */
    public actual fun remove(uri: String) {
        managerOnMain { m ->
            m.removeDownload(uri)
            state.value = state.value.filter { it.uri != uri }
        }
    }

    /** A source reading [uri]'s stored copy (over [upstream] for anything missing); null when it is not stored. */
    internal fun storedSourceFactory(
        uri: String,
        upstream: DataSource.Factory,
    ): DataSource.Factory? {
        val stored =
            runCatching { downloadIndexState(uri) == Download.STATE_COMPLETED }.getOrDefault(false)
        if (!stored) return null
        return CacheDataSource
            .Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstream)
            .setCacheWriteDataSinkFactory(null) // read only: playback never writes into the downloads
    }

    private fun downloadIndexState(uri: String): Int? {
        // The index answers from any thread; the manager may not exist yet in this process.
        val m = manager
        return if (m != null) {
            m.downloadIndex.getDownload(uri)?.state
        } else {
            androidx.media3.exoplayer.offline
                .DefaultDownloadIndex(database)
                .getDownload(uri)
                ?.state
        }
    }

    private var polling = false

    // State changes come from the listener; the bytes of a running download are polled.
    private fun publish() {
        val m = manager ?: return
        val all = mutableListOf<MediaDownload>()
        m.downloadIndex.getDownloads().use { cursor ->
            while (cursor.moveToNext()) {
                val d = cursor.download
                if (d.state == Download.STATE_REMOVING) continue
                all += toMediaDownload(d)
            }
        }
        // The running ones carry fresh progress.
        for (d in m.currentDownloads) {
            val i = all.indexOfFirst { it.uri == d.request.id }
            if (i >=
                0
            ) {
                all[i] = toMediaDownload(d)
            } else if (d.state != Download.STATE_REMOVING) {
                all += toMediaDownload(d)
            }
        }
        state.value = all
        val running = all.any { it.state == DownloadState.DOWNLOADING || it.state == DownloadState.QUEUED }
        if (running && !polling) {
            polling = true
            main.postDelayed({
                polling = false
                publish()
            }, POLL_MS)
        }
    }

    private fun toMediaDownload(d: Download): MediaDownload =
        MediaDownload(
            uri = d.request.id,
            state =
                when (d.state) {
                    Download.STATE_DOWNLOADING -> DownloadState.DOWNLOADING
                    Download.STATE_COMPLETED -> DownloadState.COMPLETED
                    Download.STATE_FAILED -> DownloadState.FAILED
                    else -> DownloadState.QUEUED
                },
            bytesDownloaded = d.bytesDownloaded,
            totalBytes =
                if (d.state == Download.STATE_COMPLETED) {
                    d.bytesDownloaded
                } else {
                    d.contentLength.takeIf { it > 0 } ?: -1
                },
            error = if (d.state == Download.STATE_FAILED) "download failed (reason ${d.failureReason})" else null,
        )

    private fun mimeTypeOf(uri: String): String? {
        val path = uri.substringBefore('#').substringBefore('?').lowercase()
        return when {
            path.endsWith(".m3u8") -> MimeTypes.APPLICATION_M3U8
            path.endsWith(".mpd") -> MimeTypes.APPLICATION_MPD
            Regex(""".*\.isml?(/manifest(\(.+\))?)?""").matches(path) -> MimeTypes.APPLICATION_SS
            else -> null
        }
    }

    private fun originOf(uri: String): String {
        val u = Uri.parse(uri)
        return "${u.scheme}://${u.encodedAuthority}"
    }

    private const val POLL_MS = 250L
}
