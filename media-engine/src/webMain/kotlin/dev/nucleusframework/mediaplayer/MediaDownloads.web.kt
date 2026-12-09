@file:OptIn(ExperimentalWasmJsInterop::class)
@file:Suppress("MatchingDeclarationName") // the actual object and its JavaScript

package dev.nucleusframework.mediaplayer

import dev.nucleusframework.mediaplayer.offline.ENTRY_PLAYLIST
import dev.nucleusframework.mediaplayer.offline.HlsPlaylists
import dev.nucleusframework.mediaplayer.offline.OfflineStore
import dev.nucleusframework.mediaplayer.offline.STREAM_PREFIX
import dev.nucleusframework.mediaplayer.offline.downloadMedia
import dev.nucleusframework.mediaplayer.offline.isDashManifest
import dev.nucleusframework.mediaplayer.offline.isSmoothManifest
import dev.nucleusframework.mediaplayer.web.WebOffline
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.js

/**
 * The web: each media's files in Cache Storage (cache `nucleus-media-downloads`, keyed
 * `https://nucleus-offline.invalid/<id>/<name>`), the list in `localStorage`. A stored media
 * plays from object URLs ([storedSource]): the file's, or for an HLS stream each playlist
 * rewritten to the object URLs of what it references. A stored DASH or Smooth Streaming stream
 * plays from its manifest's key itself: dash.js (`media-dash`) answers every request under
 * [WebOffline.ORIGIN] from Cache Storage, so the manifest's relative references, left as they are,
 * find their stored copies.
 */
@Suppress("TooManyFunctions") // the downloader, the index and the Cache Storage calls
public actual object MediaDownloads {
    private val state = MutableStateFlow(readIndex())
    public actual val downloads: StateFlow<List<MediaDownload>> get() = state

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val running = mutableMapOf<String, Job>()

    /** Starts downloading [uri] with [headers]: see the common declaration. */
    public actual fun download(
        uri: String,
        headers: Map<String, String>,
    ) {
        val existing = state.value.firstOrNull { it.uri == uri }
        if (existing != null && existing.state != DownloadState.FAILED) return
        update(MediaDownload(uri, DownloadState.QUEUED))
        running[uri] =
            scope.launch {
                val id = idOf(uri)
                try {
                    deleteStored(id)
                    update(MediaDownload(uri, DownloadState.DOWNLOADING))
                    var total = -1L
                    val entry =
                        downloadMedia(uri, headers, CacheStore(id) { total = it }) { bytes ->
                            update(MediaDownload(uri, DownloadState.DOWNLOADING, bytes, total))
                        }
                    val bytes = state.value.firstOrNull { it.uri == uri }?.bytesDownloaded ?: 0
                    entries[uri] = entry
                    update(MediaDownload(uri, DownloadState.COMPLETED, bytes, bytes))
                } catch (
                    @Suppress("TooGenericExceptionCaught") e: Throwable,
                ) {
                    if (running[uri] !=
                        null
                    ) {
                        update(MediaDownload(uri, DownloadState.FAILED, error = e.message ?: e.toString()))
                    }
                } finally {
                    running.remove(uri)
                }
            }
    }

    /** Stops and deletes [uri]'s download: see the common declaration. */
    public actual fun remove(uri: String) {
        running.remove(uri)?.cancel()
        entries.remove(uri)
        state.value = state.value.filter { it.uri != uri }
        writeIndex()
        scope.launch { deleteStored(idOf(uri)) }
    }

    // The entry name of each stored media, kept in the index with it.
    private val entries = mutableMapOf<String, String>()

    /**
     * An object URL playing [uri]'s stored copy, revoked by the caller through [onUrls] (every URL
     * made); null when it is not stored or its files are gone.
     */
    internal suspend fun storedSource(
        uri: String,
        onUrls: (List<String>) -> Unit,
    ): String? {
        if (state.value.firstOrNull { it.uri == uri }?.state != DownloadState.COMPLETED) return null
        val id = idOf(uri)
        val entry = entries[uri] ?: return null
        val made = mutableListOf<String>()
        return try {
            if (entry.startsWith(STREAM_PREFIX)) {
                keyOf(id, entry).takeIf { cachedText(it) != null }
            } else if (entry != ENTRY_PLAYLIST) {
                cachedObjectUrl(keyOf(id, entry), "video/mp4")?.also { made += it }
            } else {
                playlistUrl(id, entry, made)
            }
        } finally {
            onUrls(made)
        }
    }

    // Bottom up: what a playlist references becomes object URLs first, then the playlist itself.
    private suspend fun playlistUrl(
        id: String,
        name: String,
        made: MutableList<String>,
    ): String? {
        val text = cachedText(keyOf(id, name)) ?: return null
        val urls = mutableMapOf<String, String>()
        for (ref in HlsPlaylists.references(text)) {
            if (ref.uri in urls) continue
            val url =
                if (ref.isPlaylist) {
                    playlistUrl(id, ref.uri, made)
                } else {
                    cachedObjectUrl(keyOf(id, ref.uri), "application/octet-stream")?.also { made += it }
                } ?: return null
            urls[ref.uri] = url
        }
        return textObjectUrl(HlsPlaylists.rewrite(text) { urls[it] ?: it }, "application/vnd.apple.mpegurl").also {
            made +=
                it
        }
    }

    private fun update(download: MediaDownload) {
        if (download.state != DownloadState.QUEUED &&
            running[download.uri] == null &&
            state.value.none { it.uri == download.uri }
        ) {
            return // removed meanwhile
        }
        state.value = state.value.filter { it.uri != download.uri } + download
        if (download.state != DownloadState.DOWNLOADING) writeIndex()
    }

    // One line per media: state, bytes, total, entry, then the URI (tabs never appear in a URI).
    @Suppress("MagicNumber") // the index's field positions, written by writeIndex
    private fun readIndex(): List<MediaDownload> =
        (storageGet(INDEX_KEY) ?: "").lines().mapNotNull { line ->
            val f = line.split('\t')
            if (f.size < INDEX_FIELDS) return@mapNotNull null
            val stored = f[0] == DownloadState.COMPLETED.name
            if (stored) entries[f[4]] = f[3]
            MediaDownload(
                uri = f[4],
                state = if (stored) DownloadState.COMPLETED else DownloadState.FAILED,
                bytesDownloaded = f[1].toLongOrNull() ?: 0,
                totalBytes = f[2].toLongOrNull() ?: -1,
                error = if (stored) null else "interrupted",
            )
        }

    private fun writeIndex() {
        storageSet(
            INDEX_KEY,
            state.value.joinToString("\n") {
                listOf(
                    it.state.name,
                    it.bytesDownloaded,
                    it.totalBytes,
                    entries[it.uri].orEmpty(),
                    it.uri,
                ).joinToString("\t")
            },
        )
    }

    @Suppress("MagicNumber") // FNV-1a's offset basis and prime
    private fun idOf(uri: String): String {
        // FNV-1a, 64 bits: a stable directory-like id per URI.
        var h = -0x340d631b7bdddcdbL
        for (c in uri) {
            h = h xor c.code.toLong()
            h *= 0x100000001b3L
        }
        return h.toULong().toString(16)
    }

    private fun keyOf(
        id: String,
        name: String,
    ): String = "${WebOffline.ORIGIN}/$id/$name"

    private suspend fun deleteStored(id: String) =
        suspendCancellableCoroutine { c ->
            cacheDeletePrefix(keyOf(id, "")) {
                c.resume(Unit)
            }
        }

    private suspend fun cachedText(key: String): String? =
        suspendCancellableCoroutine { c ->
            cacheText(key) {
                c.resume(it)
            }
        }

    private suspend fun cachedObjectUrl(
        key: String,
        type: String,
    ): String? = suspendCancellableCoroutine { c -> cacheObjectUrl(key, type) { c.resume(it) } }

    /** Fetches into Cache Storage under one media's keys; [onTotal] gets a file's announced size. */
    private class CacheStore(
        private val id: String,
        private val onTotal: (Long) -> Unit,
    ) : OfflineStore {
        override val root: String = "/$id/"

        override suspend fun fetchText(
            url: String,
            headers: Map<String, String>,
        ): String =
            suspendCancellableCoroutine { c ->
                fetchTextOf(url, encode(headers)) { text, status ->
                    if (text !=
                        null
                    ) {
                        c.resume(text)
                    } else {
                        c.resumeWithException(IllegalStateException("HTTP $status for $url"))
                    }
                }
            }

        override suspend fun save(
            url: String,
            headers: Map<String, String>,
            name: String,
            onBytes: (Long) -> Unit,
        ): Long =
            suspendCancellableCoroutine { c ->
                fetchIntoCache(url, encode(headers), keyOf(id, name), onLength = {
                    if (name.startsWith("media")) onTotal(it.toLong())
                }) { bytes, status ->
                    if (bytes >= 0) {
                        onBytes(bytes.toLong())
                        c.resume(bytes.toLong())
                    } else {
                        c.resumeWithException(IllegalStateException("HTTP $status for $url"))
                    }
                }
            }

        override suspend fun saveText(
            name: String,
            text: String,
        ) = suspendCancellableCoroutine { c -> cachePutText(keyOf(id, name), text, typeOf(name)) { c.resume(Unit) } }

        private fun typeOf(name: String): String =
            when {
                isDashManifest(name) -> "application/dash+xml"
                isSmoothManifest(name) -> "application/vnd.ms-sstr+xml"
                else -> "application/vnd.apple.mpegurl"
            }

        private fun encode(headers: Map<String, String>): String =
            headers.entries.joinToString("\n") {
                "${it.key}\t${it.value}"
            }
    }

    private const val INDEX_KEY = "nucleus-media-downloads"
    private const val INDEX_FIELDS = 5
}

// ---- JavaScript: fetch, Cache Storage, localStorage ----

@Suppress("UnusedParameter") // read by the JavaScript body
private fun storageGet(
    key: String,
): String? = js("(typeof localStorage === 'undefined') ? null : localStorage.getItem(key)")

@Suppress("UnusedParameter") // read by the JavaScript body
private fun storageSet(
    key: String,
    value: String,
): Unit = js("{ if (typeof localStorage !== 'undefined') localStorage.setItem(key, value); }")

/**
 * [done] gets the text at [url] (fetched with [headers], "name<TAB>value" lines), or null and the
 * status (0: no answer).
 */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun fetchTextOf(
    url: String,
    headers: String,
    done: (String?, Int) -> Unit,
): Unit =
    js(
        """(function () {
            var init = { headers: {} };
            headers.split('\n').forEach(function (l) { var i = l.indexOf('\t'); if (i > 0) init.headers[l.substring(0, i)] = l.substring(i + 1); });
            fetch(url, init).then(function (r) {
                if (!r.ok) { done(null, r.status); return; }
                return r.text().then(function (t) { done(t, r.status); });
            }, function () { done(null, 0); });
        })()""",
    )

/**
 * Fetches [url] with [headers] and stores the body in Cache Storage under [key]; [onLength] gets
 * its Content-Length when announced, [done] the bytes stored, or -1 and the status (0: no answer).
 */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun fetchIntoCache(
    url: String,
    headers: String,
    key: String,
    onLength: (Double) -> Unit,
    done: (Double, Int) -> Unit,
): Unit =
    js(
        """(function () {
            var init = { headers: {} };
            headers.split('\n').forEach(function (l) { var i = l.indexOf('\t'); if (i > 0) init.headers[l.substring(0, i)] = l.substring(i + 1); });
            fetch(url, init).then(function (r) {
                if (!r.ok) { done(-1, r.status); return; }
                var length = Number(r.headers.get('Content-Length'));
                if (length > 0) onLength(length);
                return r.blob().then(function (b) {
                    return caches.open('nucleus-media-downloads').then(function (c) {
                        return c.put(key, new Response(b, { headers: { 'Content-Type': b.type || 'application/octet-stream', 'Content-Length': String(b.size) } }));
                    }).then(function () { done(b.size, r.status); });
                });
            }).catch(function () { done(-1, 0); });
        })()""",
    )

@Suppress("UnusedParameter") // read by the JavaScript body
private fun cachePutText(
    key: String,
    text: String,
    type: String,
    done: () -> Unit,
): Unit =
    js(
        """caches.open('nucleus-media-downloads').then(function (c) {
            return c.put(key, new Response(text, { headers: { 'Content-Type': type } }));
        }).then(function () { done(); }, function () { done(); })""",
    )

@Suppress("UnusedParameter") // read by the JavaScript body
private fun cacheText(
    key: String,
    done: (String?) -> Unit,
): Unit =
    js(
        """caches.open('nucleus-media-downloads').then(function (c) { return c.match(key); })
            .then(function (r) { return r ? r.text() : null; })
            .then(function (t) { done(t); }, function () { done(null); })""",
    )

/** [done] gets an object URL of the body stored under [key] (typed [type]), or null. */
@Suppress("UnusedParameter") // read by the JavaScript body
private fun cacheObjectUrl(
    key: String,
    type: String,
    done: (String?) -> Unit,
): Unit =
    js(
        """caches.open('nucleus-media-downloads').then(function (c) { return c.match(key); })
            .then(function (r) { return r ? r.blob() : null; })
            .then(function (b) {
                done(b ? URL.createObjectURL(b.type ? b : new Blob([b], { type: type })) : null);
            }, function () { done(null); })""",
    )

@Suppress("UnusedParameter") // read by the JavaScript body
private fun textObjectUrl(
    text: String,
    type: String,
): String = js("URL.createObjectURL(new Blob([text], { type: type }))")

@Suppress("UnusedParameter") // read by the JavaScript body
private fun cacheDeletePrefix(
    prefix: String,
    done: () -> Unit,
): Unit =
    js(
        """caches.open('nucleus-media-downloads').then(function (c) {
            return c.keys().then(function (keys) {
                return Promise.all(keys.filter(function (k) { return k.url.indexOf(prefix) === 0; }).map(function (k) { return c.delete(k); }));
            });
        }).then(function () { done(); }, function () { done(); })""",
    )

@Suppress("UnusedParameter") // read by the JavaScript body
internal fun revokeObjectUrl(url: String): Unit = js("URL.revokeObjectURL(url)")
