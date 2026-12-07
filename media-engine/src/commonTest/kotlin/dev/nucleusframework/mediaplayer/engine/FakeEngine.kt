package dev.nucleusframework.mediaplayer.engine

import dev.nucleusframework.mediaplayer.BufferedRange
import dev.nucleusframework.mediaplayer.MediaItem

/** A scripted [PlaybackEngine]: tests drive each session's events by hand and read its command log. */
internal class FakeEngine(
    private val assets: Map<String, String> = emptyMap(),
) : PlaybackEngine {
    val sessions = mutableListOf<FakeSession>()
    var throwOnOpen: Exception? = null
    var cacheCleared = 0

    val last: FakeSession get() = sessions.last()

    override fun open(
        item: MediaItem,
        listener: SessionListener,
    ): PlaybackSession {
        throwOnOpen?.let { throw it }
        return FakeSession(item, listener).also { sessions += it }
    }

    override fun assetUri(fileName: String): String? = assets[fileName]

    override fun clearCache() {
        cacheCleared++
    }
}

internal class FakeSession(
    val item: MediaItem,
    val listener: SessionListener,
) : PlaybackSession {
    val uri get() = item.uri
    val headers get() = item.headers
    var queuedItem: MediaItem? = null
    val commands = mutableListOf<String>()
    var released = false
    override var positionMs: Long = 0L
    override var bufferedRanges: List<BufferedRange>? = null
    override var seekableMs: LongRange? = null
    override var displayedFrameMs: Long? = null
    override var loopsNatively: Boolean = false
    override var queuesNext: Boolean = false

    override fun queueNext(item: MediaItem) {
        queuedItem = item
        record("queue:${item.uri}")
    }

    override fun clearNext() {
        queuedItem = null
        record("clearNext")
    }

    override fun selectTrack(id: String) = record("select:$id")

    override fun clearTrackSelection(type: dev.nucleusframework.mediaplayer.TrackType) = record("clear:$type")

    override fun setLooping(looping: Boolean) = record("looping:$looping")

    private fun record(command: String) {
        check(!released) { "$command after release" }
        commands += command
    }

    override fun play() = record("play")

    override fun pause() = record("pause")

    override fun seekTo(positionMs: Long) = record("seek:$positionMs")

    override fun setVolume(volume: Float) = record("volume:$volume")

    override fun setRate(rate: Float) = record("rate:$rate")

    override fun release() {
        released = true
    }

    fun ready(
        durationMs: Long = 10_000,
        width: Int = 320,
        height: Int = 240,
    ) = listener.onReady(MediaInfo(durationMs = durationMs, width = width, height = height, mimeType = "video/avc"))
}
