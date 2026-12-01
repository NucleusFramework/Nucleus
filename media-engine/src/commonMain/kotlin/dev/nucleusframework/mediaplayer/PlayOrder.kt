package dev.nucleusframework.mediaplayer

import kotlin.concurrent.Volatile

/**
 * A playlist's items and the order they play in: in order, or shuffled (each item once per
 * pass, the current one first). Written by the public calls, read on the serialized context.
 */
internal class PlayOrder {
    @Volatile var items: List<MediaItem> = emptyList()
        private set

    /** Index in [items] of the current item, or -1. */
    @Volatile var index: Int = -1

    /** Indices of [items] in play order. */
    @Volatile private var order: List<Int> = emptyList()

    fun set(
        items: List<MediaItem>,
        start: Int,
        shuffle: Boolean,
    ) {
        this.items = items
        index = start
        order = orderOf(items.size, start, shuffle)
    }

    /** A new order from the current item: shuffled again, or back to the playlist's. */
    fun reorder(shuffle: Boolean) {
        order = orderOf(items.size, index, shuffle)
    }

    /** The item after [from], or -1 at the end ([RepeatMode.ALL] wraps to the first). */
    fun next(
        from: Int,
        repeat: RepeatMode,
    ): Int {
        val o = order
        val at = o.indexOf(from)
        return when {
            at < 0 -> -1
            at + 1 < o.size -> o[at + 1]
            repeat == RepeatMode.ALL -> o[0]
            else -> -1
        }
    }

    /** The item before [from], or -1 at the start ([RepeatMode.ALL] wraps to the last). */
    fun previous(
        from: Int,
        repeat: RepeatMode,
    ): Int {
        val o = order
        val at = o.indexOf(from)
        return when {
            at < 0 -> -1
            at > 0 -> o[at - 1]
            repeat == RepeatMode.ALL -> o.last()
            else -> -1
        }
    }

    private fun orderOf(
        size: Int,
        first: Int,
        shuffle: Boolean,
    ): List<Int> {
        if (!shuffle || size <= 1) return List(size) { it }
        val rest = (0 until size).filter { it != first }.shuffled()
        return if (first in 0 until size) listOf(first) + rest else rest
    }
}
