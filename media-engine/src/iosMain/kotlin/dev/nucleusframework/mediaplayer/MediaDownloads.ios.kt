@file:OptIn(ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package dev.nucleusframework.mediaplayer

import dev.nucleusframework.mediaplayer.ios.IosOfflineServer
import dev.nucleusframework.mediaplayer.offline.ENTRY_PLAYLIST
import dev.nucleusframework.mediaplayer.offline.OfflineStore
import dev.nucleusframework.mediaplayer.offline.downloadMedia
import dev.nucleusframework.mediaplayer.offline.isAdaptiveManifest
import dev.nucleusframework.mediaplayer.util.TaggedLogger
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import platform.CoreCrypto.CC_SHA1
import platform.CoreCrypto.CC_SHA1_DIGEST_LENGTH
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.NSURLSession
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.downloadTaskWithRequest
import platform.Foundation.setValue
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.writeToFile
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val logger = TaggedLogger("MediaDownloads")

/**
 * iOS: the downloader of the desktop and the web (`downloadMedia`), fetched with `NSURLSession`,
 * one directory per media under Application Support (`media-downloads/<sha1>`, a `download.meta`
 * plus the files). A stored file plays from its path; a stored HLS stream through
 * [IosOfflineServer] on loopback (AVPlayer opens no playlist from a file).
 */
@Suppress("TooManyFunctions") // the downloader, its store and its metadata, as on the desktop
public actual object MediaDownloads {
    private val root: String by lazy {
        val base =
            NSFileManager.defaultManager
                .URLForDirectory(NSApplicationSupportDirectory, NSUserDomainMask, null, true, null)
                ?.path ?: TEMPORARY_ROOT
        "$base/media-downloads".also { NSFileManager.defaultManager.createDirectoryAtPath(it, true, null, null) }
    }

    private val state by lazy { MutableStateFlow(scan()) }
    public actual val downloads: StateFlow<List<MediaDownload>> get() = state

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Every change to the list and to the running jobs, in order, one at a time.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val book = Dispatchers.IO.limitedParallelism(1)
    private val running = mutableMapOf<String, Job>()
    private val workers = Semaphore(WORKERS)

    /** Starts downloading [uri] with [headers]: see the common declaration. */
    public actual fun download(
        uri: String,
        headers: Map<String, String>,
    ) {
        scope.launch(book) {
            val existing = state.value.firstOrNull { it.uri == uri }
            if (existing != null && existing.state != DownloadState.FAILED) return@launch
            put(MediaDownload(uri, DownloadState.QUEUED))
            running[uri] = scope.launch { workers.withPermit { fetch(uri, headers) } }
        }
    }

    /** Stops and deletes [uri]'s download: see the common declaration. */
    public actual fun remove(uri: String) {
        scope.launch(book) {
            running.remove(uri)?.cancel()
            NSFileManager.defaultManager.removeItemAtPath(directoryOf(uri), null)
            state.value = state.value.filter { it.uri != uri }
        }
    }

    /** What the engine opens for [uri] when it is stored: a file path, or the local server's URL. */
    internal fun storedUri(uri: String): String? {
        if (state.value.firstOrNull { it.uri == uri }?.state != DownloadState.COMPLETED) return null
        val dir = directoryOf(uri)
        val entry = readMeta(dir)?.get("entry") ?: return null
        if (!NSFileManager.defaultManager.fileExistsAtPath("$dir/$entry")) return null
        return if (entry ==
            ENTRY_PLAYLIST
        ) {
            IosOfflineServer.urlOf(dir.substringAfterLast('/'), entry)
        } else {
            "$dir/$entry"
        }
    }

    internal fun directoryOfId(id: String): String = "$root/$id"

    private suspend fun fetch(
        uri: String,
        headers: Map<String, String>,
    ) {
        val dir = directoryOf(uri)
        val files = NSFileManager.defaultManager
        files.removeItemAtPath(dir, null)
        files.createDirectoryAtPath(dir, true, null, null)
        writeMeta(dir, mapOf("uri" to uri, "state" to DownloadState.DOWNLOADING.name))
        report(MediaDownload(uri, DownloadState.DOWNLOADING))
        var total = -1L
        try {
            // AVFoundation plays neither DASH nor Smooth Streaming: a copy would never play.
            require(!isAdaptiveManifest(uri)) { "DASH and Smooth Streaming do not play on iOS: not downloaded" }
            val entry =
                downloadMedia(uri, headers, FileStore(dir) { total = it }) { bytes ->
                    // In place, while the download is still the one listed: never after it ends.
                    state.update { list ->
                        if (list.none { it.uri == uri && it.state == DownloadState.DOWNLOADING }) {
                            list
                        } else {
                            list.filter { it.uri != uri } + MediaDownload(uri, DownloadState.DOWNLOADING, bytes, total)
                        }
                    }
                }
            val bytes = sizeOf(dir)
            writeMeta(
                dir,
                mapOf(
                    "uri" to uri,
                    "state" to DownloadState.COMPLETED.name,
                    "bytes" to "$bytes",
                    "total" to "$bytes",
                    "entry" to entry,
                ),
            )
            report(MediaDownload(uri, DownloadState.COMPLETED, bytes, bytes))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            logger.w { "download of $uri failed: $e" }
            val message = e.message ?: e.toString()
            writeMeta(dir, mapOf("uri" to uri, "state" to DownloadState.FAILED.name, "error" to message))
            report(MediaDownload(uri, DownloadState.FAILED, error = message))
        } finally {
            val job = currentCoroutineContext()[Job]
            withContext(NonCancellable + book) { if (running[uri] === job) running.remove(uri) }
        }
    }

    // A download removed while its worker still reports is not brought back.
    private suspend fun report(download: MediaDownload) =
        withContext(book) {
            if (running[download.uri] == null && state.value.none { it.uri == download.uri }) return@withContext
            put(download)
        }

    private fun put(download: MediaDownload) {
        state.value = state.value.filter { it.uri != download.uri } + download
    }

    /** One media's directory: the URI's SHA-1, so the same URI always lands in the same place. */
    private fun directoryOf(uri: String): String {
        val bytes = uri.encodeToByteArray()
        val digest = UByteArray(CC_SHA1_DIGEST_LENGTH)
        bytes.usePinned { input ->
            digest.usePinned { out ->
                CC_SHA1(if (bytes.isEmpty()) null else input.addressOf(0), bytes.size.convert(), out.addressOf(0))
            }
        }
        return "$root/" + digest.joinToString("") { it.toString(HEX).padStart(2, '0') }.take(ID_LENGTH)
    }

    private fun scan(): List<MediaDownload> =
        NSFileManager.defaultManager
            .contentsOfDirectoryAtPath(root, null)
            .orEmpty()
            .mapNotNull { name ->
                val meta = readMeta("$root/$name") ?: return@mapNotNull null
                val uri = meta["uri"] ?: return@mapNotNull null
                // A download the app quit during is not running any more.
                val stored = meta["state"] == DownloadState.COMPLETED.name
                MediaDownload(
                    uri = uri,
                    state = if (stored) DownloadState.COMPLETED else DownloadState.FAILED,
                    bytesDownloaded = meta["bytes"]?.toLongOrNull() ?: 0,
                    totalBytes = meta["total"]?.toLongOrNull() ?: -1,
                    error = if (stored) null else meta["error"] ?: "interrupted",
                )
            }

    // One "key=value" per line; values never hold a line break (escaped).
    private fun readMeta(dir: String): Map<String, String>? {
        val text = NSString.stringWithContentsOfFile("$dir/$META", NSUTF8StringEncoding, null) ?: return null
        return text
            .lines()
            .filter { '=' in it }
            .associate { it.substringBefore('=') to it.substringAfter('=').replace("\\n", "\n") }
    }

    @Suppress("CAST_NEVER_SUCCEEDS") // a Kotlin String is an NSString
    private fun writeMeta(
        dir: String,
        values: Map<String, String>,
    ) {
        val text = values.entries.joinToString("\n") { (k, v) -> "$k=${v.replace("\n", "\\n")}" }
        (text as NSString).writeToFile("$dir/$META", true, NSUTF8StringEncoding, null)
    }

    private fun sizeOf(dir: String): Long =
        NSFileManager.defaultManager
            .contentsOfDirectoryAtPath(dir, null)
            .orEmpty()
            .filter { it != META }
            .sumOf { name -> fileSize("$dir/$name") }

    private fun fileSize(path: String): Long =
        (NSFileManager.defaultManager.attributesOfItemAtPath(path, null)?.get(NSFileSize) as? Number)?.toLong() ?: 0L

    /** Fetches into one media's directory; [onTotal] gets a file's announced size. */
    private class FileStore(
        private val dir: String,
        private val onTotal: (Long) -> Unit,
    ) : OfflineStore {
        override val root: String = "/${dir.substringAfterLast('/')}/"

        override suspend fun fetchText(
            url: String,
            headers: Map<String, String>,
        ): String {
            val data = dataOf(url, headers)
            return NSString.create(data, NSUTF8StringEncoding)?.toString() ?: error("not UTF-8: $url")
        }

        override suspend fun save(
            url: String,
            headers: Map<String, String>,
            name: String,
            onBytes: (Long) -> Unit,
        ): Long {
            val path = "$dir/$name"
            downloadTo(url, headers, path) { if (name.startsWith("media")) onTotal(it) }
            val bytes = fileSize(path)
            onBytes(bytes)
            return bytes
        }

        @Suppress("CAST_NEVER_SUCCEEDS") // a Kotlin String is an NSString
        override suspend fun saveText(
            name: String,
            text: String,
        ) {
            (text as NSString).writeToFile("$dir/$name", true, NSUTF8StringEncoding, null)
        }
    }

    private fun request(
        url: String,
        headers: Map<String, String>,
    ): NSMutableURLRequest {
        val r = NSMutableURLRequest(NSURL(string = url))
        headers.forEach { (k, v) -> r.setValue(v, forHTTPHeaderField = k) }
        return r
    }

    private suspend fun dataOf(
        url: String,
        headers: Map<String, String>,
    ): NSData =
        suspendCancellableCoroutine { cont ->
            val task =
                NSURLSession.sharedSession.dataTaskWithRequest(request(url, headers)) { data, response, error ->
                    val status = (response as? NSHTTPURLResponse)?.statusCode ?: 0
                    when {
                        error != null ->
                            cont.resumeWithException(
                                IllegalStateException("${error.localizedDescription} for $url"),
                            )
                        status !in HTTP_OK || data == null ->
                            cont.resumeWithException(
                                IllegalStateException("HTTP $status for $url"),
                            )
                        else -> cont.resume(data)
                    }
                }
            cont.invokeOnCancellation { task.cancel() }
            task.resume()
        }

    // To a temporary file first, moved into place in the completion handler (which deletes it after).
    private suspend fun downloadTo(
        url: String,
        headers: Map<String, String>,
        path: String,
        onTotal: (Long) -> Unit,
    ) = suspendCancellableCoroutine { cont ->
        val task =
            NSURLSession.sharedSession.downloadTaskWithRequest(request(url, headers)) { location, response, error ->
                val http = response as? NSHTTPURLResponse
                val status = http?.statusCode ?: 0
                when {
                    error != null ->
                        cont.resumeWithException(
                            IllegalStateException("${error.localizedDescription} for $url"),
                        )
                    status !in HTTP_OK || location == null ->
                        cont.resumeWithException(
                            IllegalStateException("HTTP $status for $url"),
                        )
                    else -> {
                        val files = NSFileManager.defaultManager
                        files.removeItemAtPath(path, null)
                        if (files.moveItemAtURL(location, NSURL.fileURLWithPath(path), null)) {
                            http?.expectedContentLength?.takeIf { it >= 0 }?.let(onTotal)
                            cont.resume(Unit)
                        } else {
                            cont.resumeWithException(IllegalStateException("cannot store $url"))
                        }
                    }
                }
            }
        cont.invokeOnCancellation { task.cancel() }
        task.resume()
    }

    private const val META = "download.meta"
    private const val TEMPORARY_ROOT = "/tmp"
    private const val ID_LENGTH = 20
    private const val HEX = 16
    private const val WORKERS = 2

    @Suppress("MagicNumber") // the HTTP success statuses
    private val HTTP_OK = 200L..299L
}
