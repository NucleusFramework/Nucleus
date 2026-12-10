package dev.nucleusframework.mediaplayer

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * Bytes of a media the app supplies itself, read at any position: a decrypted file, a peer-to-peer
 * download, an entry of an archive. Register it with [MediaDataSources.register] and open the URI
 * it returns like any other ([MediaPlaybackState.openUri], a [MediaItem] of a playlist).
 *
 * [read] may be called from any thread, one call at a time per source, and may suspend while the
 * bytes arrive; the player shows buffering meanwhile. Where each platform reads it: Android through
 * an ExoPlayer `DataSource`; the desktop's native engines through a loopback HTTP server with byte
 * ranges (the demuxed engine reads it directly); the web reads Matroska / WebM / Ogg / FLV by range
 * through MSE, and other containers whole into a blob first.
 */
public interface MediaDataSource {
    /** The media's size in bytes, or -1 when unknown (seeking may then be refused). */
    public val size: Long

    /**
     * Reads up to [length] bytes at [position] into [buffer] from [offset]; returns how many were
     * read, at least 1, or -1 at the end of the media. Throw to fail playback with a
     * [VideoPlayerError.SourceError].
     */
    public suspend fun read(
        position: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int

    /** Called once the source is unregistered. */
    public fun close() {}
}

/** The registry that turns a [MediaDataSource] into a URI every engine opens. */
@OptIn(ExperimentalAtomicApi::class)
public object MediaDataSources {
    /** The scheme of the URIs [register] returns. */
    public const val SCHEME: String = "nucleus-data"

    private val sources = AtomicReference(emptyMap<String, Pair<MediaDataSource, String>>())
    private val nextId = AtomicLong(0L)

    /**
     * Registers [source] and returns its URI, `nucleus-data://<id>/<fileName>`. [fileName] names
     * the media the way a file would (`movie.mkv`): its extension tells the container, as for a
     * file or a URL. The source stays registered until [unregister]; open the URI as often as
     * needed meanwhile.
     */
    public fun register(
        source: MediaDataSource,
        fileName: String,
    ): String {
        val id = nextId.incrementAndFetch().toString()
        val name = fileName.substringAfterLast('/').ifEmpty { "media" }
        while (true) {
            val current = sources.load()
            if (sources.compareAndSet(current, current + (id to (source to name)))) break
        }
        return "$SCHEME://$id/$name"
    }

    /** Forgets the source behind [uri] and closes it; a player still reading it fails. */
    public fun unregister(uri: String) {
        val id = idOf(uri) ?: return
        while (true) {
            val current = sources.load()
            val entry = current[id] ?: return
            if (sources.compareAndSet(current, current - id)) {
                entry.first.close()
                return
            }
        }
    }

    /** Whether [uri] is one of [register]'s. */
    internal fun isDataUri(uri: String): Boolean = uri.startsWith("$SCHEME://")

    /** The source behind [uri], or null when it is not registered (any more). */
    internal fun lookup(uri: String): MediaDataSource? = idOf(uri)?.let { sources.load()[it]?.first }

    /** The id of [uri]'s source (its authority). */
    internal fun idOf(uri: String): String? =
        if (isDataUri(uri)) uri.removePrefix("$SCHEME://").substringBefore('/').takeIf { it.isNotEmpty() } else null

    /** The file name [uri] was registered with. */
    internal fun fileNameOf(uri: String): String = uri.removePrefix("$SCHEME://").substringAfter('/', "media")
}
