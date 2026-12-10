@file:Suppress("MagicNumber")

package dev.nucleusframework.mediaplayer.engine.demuxed

import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.engine.PlaybackEngine
import dev.nucleusframework.mediaplayer.engine.PlaybackSession
import dev.nucleusframework.mediaplayer.engine.SessionListener

/**
 * The containers [DemuxedPlaybackSession] plays where the OS player cannot: Matroska / WebM, Ogg
 * and FLV, told by their extension, or by their first bytes for a local file without one.
 */
internal object DemuxedContainers {
    private val EXTENSIONS = setOf("mkv", "mka", "mk3d", "webm", "ogg", "oga", "ogv", "opus", "flv")

    /** Whether [uri] names one of the containers, by its path's extension (query and fragment ignored). */
    fun hasExtension(uri: String): Boolean {
        val path = uri.substringBefore('#').substringBefore('?')
        val name = path.substringAfterLast('/')
        if (!name.contains('.')) return false
        return name.substringAfterLast('.').lowercase() in EXTENSIONS
    }

    /** Whether [head] (the first bytes of a file) starts like one of the containers. */
    fun hasMagic(head: ByteArray): Boolean {
        fun at(vararg bytes: Int) =
            head.size >= bytes.size && bytes.indices.all { (head[it].toInt() and 0xFF) == bytes[it] }
        return at(0x1A, 0x45, 0xDF, 0xA3) ||
            // EBML
            at('O'.code, 'g'.code, 'g'.code, 'S'.code) ||
            at('F'.code, 'L'.code, 'V'.code, 0x01)
    }

    const val MAGIC_LENGTH = 4
}

/**
 * Sends each item to [demuxed] when [routes] says its container is one the OS player refuses, to
 * [primary] otherwise. Asset URIs and the clearing of caches stay the primary engine's.
 */
internal class RoutingPlaybackEngine(
    private val primary: PlaybackEngine,
    private val demuxed: PlaybackEngine,
    private val routes: (MediaItem) -> Boolean,
) : PlaybackEngine {
    override fun open(
        item: MediaItem,
        listener: SessionListener,
    ): PlaybackSession =
        if (item.format == null &&
            routes(item)
        ) {
            demuxed.open(item, listener)
        } else {
            primary.open(item, listener)
        }

    override fun assetUri(fileName: String): String? = primary.assetUri(fileName)

    override fun clearCache() = primary.clearCache()
}
