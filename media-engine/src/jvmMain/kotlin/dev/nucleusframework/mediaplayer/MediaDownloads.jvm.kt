package dev.nucleusframework.mediaplayer

import dev.nucleusframework.core.runtime.NucleusApp
import dev.nucleusframework.mediaplayer.desktop.OfflineServer
import dev.nucleusframework.mediaplayer.offline.ENTRY_PLAYLIST
import dev.nucleusframework.mediaplayer.offline.OfflineStore
import dev.nucleusframework.mediaplayer.offline.STREAM_PREFIX
import dev.nucleusframework.mediaplayer.offline.downloadMedia
import dev.nucleusframework.mediaplayer.util.TaggedLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future

private val logger = TaggedLogger("MediaDownloads")

/**
 * Desktop: one directory per media under the app's data directory (`<id>/download.properties`
 * plus the files), fetched with `java.net.http` on two worker threads. A stored file plays from
 * its path; a stored stream (HLS, DASH, Smooth Streaming) through [OfflineServer], which serves its
 * directory.
 */
public actual object MediaDownloads {
    private val root: File by lazy {
        val dir = System.getProperty("nucleus.media.downloadsDir")?.let(::File) ?: defaultDirectory()
        dir.apply { mkdirs() }
    }

    private val state by lazy { MutableStateFlow(scan()) }
    public actual val downloads: StateFlow<List<MediaDownload>> get() = state

    private val workers =
        Executors.newFixedThreadPool(2) { r -> Thread(r, "media-downloads").apply { isDaemon = true } }
    private val running = ConcurrentHashMap<String, Future<*>>()
    private val client: HttpClient by lazy {
        HttpClient
            .newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()
    }

    /** Starts downloading [uri] with [headers]: see the common declaration. */
    public actual fun download(
        uri: String,
        headers: Map<String, String>,
    ) {
        synchronized(this) {
            val existing = state.value.firstOrNull { it.uri == uri }
            if (existing != null && existing.state != DownloadState.FAILED) return
            update(MediaDownload(uri, DownloadState.QUEUED))
            running[uri] = workers.submit { fetch(uri, headers) }
        }
    }

    /** Stops and deletes [uri]'s download: see the common declaration. */
    public actual fun remove(uri: String) {
        synchronized(this) {
            running.remove(uri)?.cancel(true)
            directoryOf(uri).deleteRecursively()
            state.value = state.value.filter { it.uri != uri }
        }
    }

    /** What the engine opens for [uri] when it is stored: a file URI, or the local server's URL. */
    internal fun storedUri(uri: String): String? {
        if (state.value.firstOrNull { it.uri == uri }?.state != DownloadState.COMPLETED) return null
        val dir = directoryOf(uri)
        val entry = readMeta(dir)?.getProperty("entry") ?: return null
        val file = storedFile(dir, entry)
        if (file?.isFile != true) return null
        val stream = entry == ENTRY_PLAYLIST || entry.startsWith(STREAM_PREFIX)
        return if (stream) OfflineServer.urlOf(dir.name, entry) else file.toURI().toString()
    }

    internal fun directoryOfId(id: String): File = File(root, id)

    private fun fetch(
        uri: String,
        headers: Map<String, String>,
    ) {
        val dir = directoryOf(uri)
        dir.deleteRecursively()
        dir.mkdirs()
        writeMeta(dir, uri, DownloadState.DOWNLOADING, 0, -1, null)
        update(MediaDownload(uri, DownloadState.DOWNLOADING))
        var total = -1L
        try {
            val entry =
                runBlocking {
                    downloadMedia(uri, headers, FileStore(dir) { total = it }) { bytes ->
                        if (!Thread.currentThread().isInterrupted) {
                            update(MediaDownload(uri, DownloadState.DOWNLOADING, bytes, if (total >= 0) total else -1))
                        }
                    }
                }
            val bytes = dir.walkTopDown().filter { it.isFile && it.name != META }.sumOf { it.length() }
            writeMeta(dir, uri, DownloadState.COMPLETED, bytes, bytes, null, entry)
            update(MediaDownload(uri, DownloadState.COMPLETED, bytes, bytes))
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            if (Thread.currentThread().isInterrupted || running[uri] == null) return // removed meanwhile
            logger.w { "download of $uri failed: $e" }
            writeMeta(dir, uri, DownloadState.FAILED, 0, -1, e.message ?: e.toString())
            update(MediaDownload(uri, DownloadState.FAILED, error = e.message ?: e.toString()))
        } finally {
            running.remove(uri)
        }
    }

    private fun update(download: MediaDownload) {
        synchronized(this) {
            val list = state.value.filter { it.uri != download.uri }
            // A download removed while its worker still reports is not brought back.
            if (download.state != DownloadState.QUEUED &&
                running[download.uri] == null &&
                state.value.none { it.uri == download.uri }
            ) {
                return
            }
            state.value = list + download
        }
    }

    /** One media's directory: the URI's SHA-1, so the same URI always lands in the same place. */
    private fun directoryOf(uri: String): File {
        val digest = MessageDigest.getInstance("SHA-1").digest(uri.toByteArray())
        return File(root, digest.joinToString("") { "%02x".format(it) }.take(ID_LENGTH))
    }

    private fun scan(): List<MediaDownload> =
        root.listFiles().orEmpty().mapNotNull { dir ->
            val meta = readMeta(dir) ?: return@mapNotNull null
            val uri = meta.getProperty("uri") ?: return@mapNotNull null
            val stateName = meta.getProperty("state")
            // A download the app quit during is not running any more.
            val stored = stateName == DownloadState.COMPLETED.name
            MediaDownload(
                uri = uri,
                state = if (stored) DownloadState.COMPLETED else DownloadState.FAILED,
                bytesDownloaded = meta.getProperty("bytes")?.toLongOrNull() ?: 0,
                totalBytes = meta.getProperty("total")?.toLongOrNull() ?: -1,
                error = if (stored) null else meta.getProperty("error") ?: "interrupted",
            )
        }

    private fun readMeta(dir: File): Properties? {
        val file = File(dir, META)
        if (!file.isFile) return null
        return Properties().apply { file.inputStream().use(::load) }
    }

    @Suppress("LongParameterList") // one per stored field
    private fun writeMeta(
        dir: File,
        uri: String,
        state: DownloadState,
        bytes: Long,
        total: Long,
        error: String?,
        entry: String? = null,
    ) {
        val p = Properties()
        p["uri"] = uri
        p["state"] = state.name
        p["bytes"] = bytes.toString()
        p["total"] = total.toString()
        error?.let { p["error"] = it }
        entry?.let { p["entry"] = it }
        File(dir, META).outputStream().use { p.store(it, null) }
    }

    private fun defaultDirectory(): File {
        val app = runCatching { NucleusApp.appId }.getOrNull()?.takeIf { it.isNotBlank() } ?: "nucleus"
        val os = System.getProperty("os.name").orEmpty()
        val home = System.getProperty("user.home")
        val base =
            when {
                os.startsWith("Windows") -> System.getenv("LOCALAPPDATA")?.let(::File) ?: File(home, "AppData/Local")
                os.startsWith("Mac") -> File(home, "Library/Application Support")
                else -> System.getenv("XDG_DATA_HOME")?.let(::File) ?: File(home, ".local/share")
            }
        return File(File(base, app), "media-downloads")
    }

    /** Fetches into one media's directory; [onTotal] gets a file's announced size. */
    private class FileStore(
        private val dir: File,
        private val onTotal: (Long) -> Unit,
    ) : OfflineStore {
        override val root: String = "/${dir.name}/"

        private fun fileOf(name: String): File =
            requireNotNull(storedFile(dir, name)) { "unsafe stored name $name" }.apply { parentFile.mkdirs() }

        override suspend fun fetchText(
            url: String,
            headers: Map<String, String>,
        ): String {
            val response = client.send(request(url, headers), HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() !in HTTP_OK) throw IOException("HTTP ${response.statusCode()} for $url")
            return response.body()
        }

        override suspend fun save(
            url: String,
            headers: Map<String, String>,
            name: String,
            onBytes: (Long) -> Unit,
        ): Long {
            val response = client.send(request(url, headers), HttpResponse.BodyHandlers.ofInputStream())
            if (response.statusCode() !in HTTP_OK) {
                response.body().close()
                throw IOException("HTTP ${response.statusCode()} for $url")
            }
            response
                .headers()
                .firstValueAsLong(
                    "Content-Length",
                ).ifPresent { if (name.startsWith("media")) onTotal(it) }
            var stored = 0L
            response.body().use { input ->
                fileOf(name).outputStream().use { out ->
                    val buffer = ByteArray(BUFFER)
                    while (true) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        stored += n
                        onBytes(stored)
                    }
                }
            }
            return stored
        }

        override suspend fun saveText(
            name: String,
            text: String,
        ) {
            fileOf(name).writeText(text)
        }

        private fun request(
            url: String,
            headers: Map<String, String>,
        ): HttpRequest =
            HttpRequest
                .newBuilder(URI(url))
                .GET()
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .build()
    }

    private const val META = "download.properties"
    private const val ID_LENGTH = 20
    private const val BUFFER = 64 * 1024

    @Suppress("MagicNumber") // the HTTP success statuses
    private val HTTP_OK = 200..299
}

/**
 * The file of the stored [name] in [dir], or null for a name that would leave it: a stream's
 * name is a path (`s/<host>/<path>`), each segment kept as it is but for the characters
 * Windows refuses in a file name, percent-encoded.
 */
internal fun storedFile(
    dir: File,
    name: String,
): File? {
    val parts = name.split('/')
    if (parts.any { it == "." || it == ".." }) return null
    return File(dir, parts.joinToString(File.separator) { part -> fileSafe(part.ifEmpty { "_" }) })
}

private fun fileSafe(segment: String): String =
    if (segment.none { it in WINDOWS_RESERVED }) {
        segment
    } else {
        buildString {
            for (c in segment) if (c in WINDOWS_RESERVED) append("%%%02X".format(c.code)) else append(c)
        }
    }

// The characters Windows refuses in a file name.
private const val WINDOWS_RESERVED = ":*|\\\"<>?"
