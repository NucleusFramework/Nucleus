package dev.nucleusframework.mediaplayer.offline

/**
 * Where a download is stored, by a platform downloader of ours (the desktop, the web). Each media
 * gets its own space; [save] / [saveText] write a name within it.
 */
internal interface OfflineStore {
    /**
     * The absolute path the stored names are served under (`/<id>/`): a DASH or Smooth Streaming
     * manifest's absolute references are rewritten to it.
     */
    val root: String

    /** The text at [url] (a playlist), fetched with [headers]; throws on an HTTP error. */
    suspend fun fetchText(
        url: String,
        headers: Map<String, String>,
    ): String

    /**
     * Fetches [url] with [headers] and stores it as [name]; [onBytes] gets the bytes stored as they
     * come (a running count). Returns the bytes stored; throws on an HTTP error.
     */
    suspend fun save(
        url: String,
        headers: Map<String, String>,
        name: String,
        onBytes: (Long) -> Unit,
    ): Long

    /** Stores [text] as [name]. */
    suspend fun saveText(
        name: String,
        text: String,
    )
}

/**
 * The name a stored media plays from: [ENTRY_PLAYLIST] for an HLS stream, the manifest's
 * [storedNameOf] for DASH and Smooth Streaming (under [STREAM_PREFIX]), else `media<ext>`.
 */
internal const val ENTRY_PLAYLIST: String = "index.m3u8"

/**
 * Downloads [uri] into [store]: a file as one entry, an HLS playlist with everything it
 * references, each playlist rewritten to the local names (`p<n>.m3u8`, `r<n><ext>`) so the stored
 * copy plays from its own space, a DASH or Smooth Streaming manifest with every segment of every
 * representation under the names its URLs mirror ([storedNameOf]). [onProgress] gets the bytes
 * stored so far. Returns the entry name.
 */
internal suspend fun downloadMedia(
    uri: String,
    headers: Map<String, String>,
    store: OfflineStore,
    onProgress: (Long) -> Unit,
): String {
    if (isAdaptiveManifest(uri)) return downloadAdaptive(uri, headers, store, onProgress)
    if (!isHlsPlaylist(uri)) {
        val name = "media${extensionOf(uri)}"
        store.save(uri, headers, name, onProgress)
        return name
    }
    var counter = 0
    var stored = 0L

    suspend fun playlist(
        url: String,
        name: String,
    ) {
        val text = store.fetchText(url, headers)
        val names = mutableMapOf<String, String>()
        for (ref in HlsPlaylists.references(text)) {
            if (ref.uri in names) continue
            val absolute = resolveUrl(url, ref.uri)
            val local = if (ref.isPlaylist) "p${++counter}.m3u8" else "r${++counter}${extensionOf(absolute)}"
            names[ref.uri] = local
            if (ref.isPlaylist) {
                playlist(absolute, local)
            } else {
                val before = stored
                stored += store.save(absolute, headers, local) { onProgress(before + it) }
                onProgress(stored)
            }
        }
        store.saveText(name, HlsPlaylists.rewrite(text) { names[it] ?: it })
    }
    playlist(uri, ENTRY_PLAYLIST)
    return ENTRY_PLAYLIST
}

/** A DASH or Smooth Streaming manifest (by its URI). */
internal fun isAdaptiveManifest(uri: String): Boolean = isDashManifest(uri) || isSmoothManifest(uri)

// The manifest is stored last, rewritten, so a stream whose segments failed has no entry.
private suspend fun downloadAdaptive(
    uri: String,
    headers: Map<String, String>,
    store: OfflineStore,
    onProgress: (Long) -> Unit,
): String {
    val text = store.fetchText(uri, headers)
    val manifest = if (isDashManifest(uri)) DashManifests.read(text, uri) else SmoothManifests.read(text, uri)
    var stored = 0L
    for (url in manifest.resources) {
        val before = stored
        stored += store.save(url, headers, storedNameOf(url)) { onProgress(before + it) }
        onProgress(stored)
    }
    val entry = storedNameOf(uri)
    store.saveText(entry, rewriteManifest(text, uri, store.root))
    return entry
}

/** Whether [uri] names an HLS playlist (by its extension). */
internal fun isHlsPlaylist(uri: String): Boolean = pathOf(uri).endsWith(".m3u8", ignoreCase = true)

/** The extension of [url]'s last path segment, dot included (`.m4s`), or empty. */
internal fun extensionOf(url: String): String {
    val segment = pathOf(url).substringAfterLast('/')
    val dot = segment.lastIndexOf('.')
    val ext = if (dot < 0) "" else segment.substring(dot)
    return if (ext.length in 2..MAX_EXTENSION && ext.drop(1).all { it.isLetterOrDigit() }) ext.lowercase() else ""
}

private const val MAX_EXTENSION = 6
private const val SCHEME_SEPARATOR = "://"

internal fun pathOf(url: String): String = url.substringBefore('#').substringBefore('?')

/** [ref] resolved against [base] as a browser would (RFC 3986 for the cases playlists use). */
internal fun resolveUrl(
    base: String,
    ref: String,
): String {
    if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(ref)) return ref
    // An absolute base has an origin; a path-only one (a page-relative `/fixtures/x.m3u8`) has none.
    val schemeEnd = base.indexOf(SCHEME_SEPARATOR)
    val origin =
        if (schemeEnd <
            0
        ) {
            ""
        } else {
            base.substring(
                0,
                base.indexOf('/', schemeEnd + SCHEME_SEPARATOR.length).let {
                    if (it <
                        0
                    ) {
                        base.length
                    } else {
                        it
                    }
                },
            )
        }
    if (ref.startsWith("//")) return if (schemeEnd < 0) ref else base.substring(0, schemeEnd + 1) + ref
    if (ref.startsWith("/")) return origin + normalize(ref)
    val basePath = pathOf(base).removePrefix(origin).substringBeforeLast('/', "")
    return origin + normalize("$basePath/$ref")
}

/** [path] without `.` and `..` segments (its query kept). */
private fun normalize(path: String): String {
    val query = path.substringAfter('?', "").let { if (it.isEmpty()) "" else "?$it" }
    val out = ArrayDeque<String>()
    for (part in path.substringBefore('?').split('/')) {
        when (part) {
            "", "." -> Unit
            ".." -> out.removeLastOrNull()
            else -> out.addLast(part)
        }
    }
    val trailing = if (path.substringBefore('?').endsWith("/")) "/" else ""
    return "/" + out.joinToString("/") + trailing + query
}

/** Reading and rewriting the URIs an HLS playlist references. */
internal object HlsPlaylists {
    /** A URI a playlist references; [isPlaylist] for a variant or a rendition. */
    data class Reference(
        val uri: String,
        val isPlaylist: Boolean,
    )

    private val uriAttribute = Regex("URI=\"([^\"]*)\"")

    // Tags whose URI attribute names another playlist, and those naming a resource to store.
    private val playlistTags = listOf("#EXT-X-MEDIA:", "#EXT-X-I-FRAME-STREAM-INF:")
    private val resourceTags = listOf("#EXT-X-MAP:", "#EXT-X-KEY:", "#EXT-X-SESSION-KEY:")

    /** The URIs [text] references, in order: variants and renditions, init segments, keys, segments. */
    fun references(text: String): List<Reference> {
        val out = mutableListOf<Reference>()
        var variantNext = false
        for (raw in text.lines()) {
            val line = raw.trim()
            when {
                line.isEmpty() -> Unit
                line.startsWith("#EXT-X-STREAM-INF") -> variantNext = true
                line.startsWith("#") -> {
                    val uri = uriAttribute.find(line)?.groupValues?.get(1)
                    if (uri != null && isStorable(uri)) {
                        when {
                            playlistTags.any { line.startsWith(it) } -> out += Reference(uri, true)
                            resourceTags.any { line.startsWith(it) } -> out += Reference(uri, false)
                        }
                    }
                }
                else -> {
                    out += Reference(line, variantNext || isHlsPlaylist(line))
                    variantNext = false
                }
            }
        }
        return out
    }

    /** [text] with every referenced URI replaced by [replace]'s answer. */
    fun rewrite(
        text: String,
        replace: (String) -> String,
    ): String =
        text.lines().joinToString("\n") { raw ->
            val line = raw.trim()
            when {
                line.isEmpty() -> raw
                line.startsWith("#") -> uriAttribute.replace(raw) { "URI=\"${replace(it.groupValues[1])}\"" }
                else -> replace(line)
            }
        }

    // Keys a platform resolves itself (FairPlay `skd:`) or inline data are not fetched.
    private fun isStorable(uri: String): Boolean = !uri.startsWith("skd:") && !uri.startsWith("data:")
}
