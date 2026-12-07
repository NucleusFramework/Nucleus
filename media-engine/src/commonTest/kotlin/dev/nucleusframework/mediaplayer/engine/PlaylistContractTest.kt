package dev.nucleusframework.mediaplayer.engine

import dev.nucleusframework.mediaplayer.AdaptiveFormat
import dev.nucleusframework.mediaplayer.BufferedRange
import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.MediaItem
import dev.nucleusframework.mediaplayer.MediaPlaybackState
import dev.nucleusframework.mediaplayer.POSITION_TICK_MS
import dev.nucleusframework.mediaplayer.PRELOAD_MS
import dev.nucleusframework.mediaplayer.PlayerTrace
import dev.nucleusframework.mediaplayer.RepeatMode
import dev.nucleusframework.mediaplayer.VideoPlayerError
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The playlist rules (`docs/internals/media-player.md`, "Contract", Playlist) on a scripted engine. */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistContractTest {
    private val items = listOf(MediaItem("a.mp4"), MediaItem("b.mp4"), MediaItem("c.mp4"))

    private fun contract(block: suspend TestScope.(MediaPlaybackState, FakeEngine, MutableList<PlayerTrace>) -> Unit) =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val engine = FakeEngine()
            val player = MediaPlaybackState(engine, dispatcher, dispatcher)
            val trace = mutableListOf<PlayerTrace>()
            player.traceObserver = { trace += it }
            try {
                block(player, engine, trace)
            } finally {
                player.dispose()
                runCurrent()
            }
        }

    /** Plays the current session close enough to its end that the next item gets prepared. */
    private fun TestScope.nearEnd(
        session: FakeSession,
        durationMs: Long = 10_000,
    ) {
        session.positionMs = durationMs - PRELOAD_MS + 1
        advanceTimeBy(POSITION_TICK_MS + 1)
        runCurrent()
    }

    @Test
    fun openUriKeepsTheFormatAndHeadersOnTheSignedUrl() =
        contract { player, engine, _ ->
            val uri = "https://example.org/media?sig=a%2Fb"
            val headers = mapOf("Authorization" to "Bearer token")
            player.openUri(uri, format = AdaptiveFormat.DASH, headers = headers)
            runCurrent()
            assertEquals(MediaItem(uri, headers = headers, format = AdaptiveFormat.DASH), engine.last.item)
            player.openUri(uri)
            runCurrent()
            assertEquals(MediaItem(uri), engine.last.item)
        }

    @Test
    fun preparedAndGaplessItemsCarryTheirOwnFormat() =
        contract { player, engine, _ ->
            val hls = MediaItem("https://example.org/watch?sig=1", format = AdaptiveFormat.HLS)
            val dash = hls.copy(uri = "https://example.org/watch?sig=2", format = AdaptiveFormat.DASH)
            for (gapless in listOf(false, true)) {
                player.setPlaylist(listOf(hls, dash))
                runCurrent()
                val first = engine.last
                assertEquals(hls, first.item)
                first.queuesNext = gapless
                first.ready()
                runCurrent()
                nearEnd(first)
                assertEquals(dash, if (gapless) first.queuedItem else engine.last.item)
            }
        }

    @Test
    fun theNextItemIsPreparedAheadAndSwappedInWithoutLoading() =
        contract { player, engine, trace ->
            player.setPlaylist(items)
            runCurrent()
            val a = engine.last
            a.ready()
            runCurrent()
            nearEnd(a)
            assertEquals(2, engine.sessions.size, "the next item is opened ahead")
            val b = engine.last
            assertEquals("b.mp4", b.uri)
            assertFalse("play" in b.commands, "prepared paused")
            b.bufferedRanges = listOf(BufferedRange(1.0, 3.0))
            b.ready(durationMs = 4_000)
            runCurrent()
            assertTrue(player.bufferedRanges.isEmpty(), "a prepared item's buffer stays private")
            trace.clear()
            a.listener.onEnded()
            runCurrent()
            assertTrue(a.released)
            assertEquals(1, player.currentIndex)
            assertTrue(player.isPlaying && player.hasMedia && !player.isLoading)
            assertEquals(4.0, player.duration)
            assertEquals(0.0, player.currentTime)
            assertEquals(b.bufferedRanges, player.bufferedRanges)
            assertTrue("play" in b.commands)
            assertEquals(listOf<PlayerTrace>(PlayerTrace.ItemChanged(1)), trace, "no loading state in between")
        }

    @Test
    fun anUnpreparedNextItemOpensAtTheEnd() =
        contract { player, engine, trace ->
            player.setPlaylist(items)
            runCurrent()
            engine.last.ready()
            runCurrent()
            engine.last.listener.onEnded()
            runCurrent()
            assertEquals(1, player.currentIndex)
            assertEquals("b.mp4", engine.last.uri)
            assertTrue(player.isLoading)
            engine.last.ready()
            runCurrent()
            assertTrue(player.isPlaying)
            assertTrue(trace.contains(PlayerTrace.ItemChanged(1)))
            assertFalse(trace.contains(PlayerTrace.Ended))
        }

    @Test
    fun theEndOfTheLastItemEndsThePlaylistOnce() =
        contract { player, engine, trace ->
            var ended = 0
            player.onPlaybackEnded = { ended++ }
            player.setPlaylist(items, startIndex = 2)
            runCurrent()
            engine.last.ready()
            runCurrent()
            engine.last.listener.onEnded()
            runCurrent()
            assertEquals(2, player.currentIndex)
            assertFalse(player.isPlaying)
            assertEquals(1, trace.count { it == PlayerTrace.Ended })
            runCurrent()
            assertEquals(1, ended)
        }

    @Test
    fun repeatAllGoesBackToTheFirstItem() =
        contract { player, engine, trace ->
            player.repeatMode = RepeatMode.ALL
            player.setPlaylist(items, startIndex = 2)
            runCurrent()
            engine.last.ready()
            runCurrent()
            engine.last.listener.onEnded()
            runCurrent()
            assertEquals(0, player.currentIndex)
            assertEquals("a.mp4", engine.last.uri)
            assertTrue(trace.contains(PlayerTrace.ItemChanged(0)))
        }

    @Test
    fun repeatOneLoopsTheItem() =
        contract { player, engine, _ ->
            player.setPlaylist(items)
            player.repeatMode = RepeatMode.ONE
            assertTrue(player.loop)
            runCurrent()
            val a = engine.last
            a.ready()
            runCurrent()
            nearEnd(a)
            assertEquals(1, engine.sessions.size, "no next item to prepare while looping")
            a.listener.onEnded()
            runCurrent()
            assertEquals(0, player.currentIndex)
            assertFalse(a.released)
        }

    @Test
    fun nextPreviousAndSkipToNavigate() =
        contract { player, engine, _ ->
            player.setPlaylist(items, initializeplayerState = InitialPlayerState.PAUSE)
            runCurrent()
            engine.last.ready()
            runCurrent()
            player.next()
            assertEquals(1, player.currentIndex)
            assertTrue(player.isLoading, "the next item loads at once")
            runCurrent()
            assertEquals("b.mp4", engine.last.uri)
            engine.last.ready()
            runCurrent()
            assertFalse(player.isPlaying, "keeps paused")
            player.skipTo(2)
            runCurrent()
            engine.last.ready()
            runCurrent()
            assertFalse(player.hasNext)
            player.next()
            runCurrent()
            assertEquals(2, player.currentIndex, "no next item: nothing")
            player.previous()
            runCurrent()
            assertEquals(1, player.currentIndex, "within the first seconds: the previous item")
        }

    @Test
    fun previousAfterTheFirstSecondsRestartsTheItem() =
        contract { player, engine, _ ->
            player.setPlaylist(items, startIndex = 1)
            runCurrent()
            val b = engine.last
            b.ready()
            runCurrent()
            b.positionMs = 5_000
            advanceTimeBy(POSITION_TICK_MS + 1)
            runCurrent()
            player.previous()
            assertEquals(1, player.currentIndex)
            assertEquals(0L, player.positionMs)
            runCurrent()
            assertTrue("seek:0" in b.commands)
        }

    @Test
    fun shufflePlaysEveryItemOncePerPass() =
        contract { player, engine, _ ->
            val many = (0 until 6).map { MediaItem("$it.mp4") }
            player.shuffle = true
            player.setPlaylist(many, startIndex = 3)
            runCurrent()
            val seen = mutableListOf(player.currentIndex)
            repeat(many.size - 1) {
                engine.last.ready()
                runCurrent()
                engine.last.listener.onEnded()
                runCurrent()
                seen += player.currentIndex
            }
            assertEquals(3, seen.first())
            assertEquals(many.indices.toSet(), seen.toSet())
            assertFalse(player.hasNext)
        }

    @Test
    fun aNextItemThatFailsWhilePreparedReportsItsErrorAtItsTurn() =
        contract { player, engine, _ ->
            player.setPlaylist(items)
            runCurrent()
            val a = engine.last
            a.ready()
            runCurrent()
            nearEnd(a)
            engine.last.listener.onError(SessionErrorKind.Source, "gone")
            runCurrent()
            assertTrue(player.isPlaying && player.error == null, "the current item is unaffected")
            a.listener.onEnded()
            runCurrent()
            assertEquals(1, player.currentIndex)
            engine.last.listener.onError(SessionErrorKind.Source, "gone")
            runCurrent()
            assertIs<VideoPlayerError.SourceError>(player.error)
            player.next()
            runCurrent()
            assertEquals(2, player.currentIndex, "next() recovers")
            assertEquals(null, player.error)
        }

    @Test
    fun anEngineThatQueuesContinuesIntoTheNextItemInItsOwnSession() =
        contract { player, engine, trace ->
            player.setPlaylist(items)
            runCurrent()
            val a = engine.last
            a.queuesNext = true
            a.bufferedRanges = listOf(BufferedRange(0.0, 9.0))
            a.ready()
            runCurrent()
            nearEnd(a)
            assertEquals(1, engine.sessions.size, "no second session")
            assertTrue("queue:b.mp4" in a.commands)
            trace.clear()
            assertEquals(listOf(BufferedRange(0.0, 9.0)), player.bufferedRanges)
            a.bufferedRanges = emptyList()
            a.listener.onItemTransition(MediaInfo(durationMs = 4_000, width = 320, height = 240))
            runCurrent()
            assertEquals(1, player.currentIndex)
            assertEquals(4.0, player.duration)
            assertEquals(0.0, player.currentTime)
            assertTrue(player.isPlaying && player.hasMedia && !player.isLoading)
            assertFalse(a.released)
            assertTrue(player.isBufferedRangeSupported && player.bufferedRanges.isEmpty())
            assertEquals(listOf<PlayerTrace>(PlayerTrace.ItemChanged(1)), trace)
            player.shuffle = true
            runCurrent()
            nearEnd(a)
            player.repeatMode = RepeatMode.ALL
            runCurrent()
            assertTrue("clearNext" in a.commands, "a queued item the playlist no longer follows is cleared")
        }

    @Test
    fun openUriIsAOneItemPlaylist() =
        contract { player, _, _ ->
            player.openUri("x.mp4")
            assertEquals(listOf(MediaItem("x.mp4")), player.playlist)
            assertEquals(0, player.currentIndex)
            assertFalse(player.hasNext)
        }
}
