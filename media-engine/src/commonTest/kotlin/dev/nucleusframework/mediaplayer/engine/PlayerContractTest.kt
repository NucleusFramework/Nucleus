package dev.nucleusframework.mediaplayer.engine

import dev.nucleusframework.mediaplayer.BufferedRange
import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.MAX_PLAYBACK_SPEED
import dev.nucleusframework.mediaplayer.MIN_PLAYBACK_SPEED
import dev.nucleusframework.mediaplayer.MediaPlaybackState
import dev.nucleusframework.mediaplayer.POSITION_TICK_MS
import dev.nucleusframework.mediaplayer.VideoPlayerError
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The player contract (`docs/internals/media-player.md`, "Contract"), checked on the common
 * implementation against a scripted engine. Runs on every target, so the rules hold the same
 * way on each; the conformance suite then checks every real engine against the same rules.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlayerContractTest {
    private fun contract(block: suspend TestScope.(MediaPlaybackState, FakeEngine) -> Unit) =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val engine = FakeEngine(assets = mapOf("intro.mp4" to "asset:///intro.mp4"))
            val player = MediaPlaybackState(engine, dispatcher, dispatcher)
            try {
                block(player, engine)
            } finally {
                player.dispose()
                runCurrent()
            }
        }

    private fun TestScope.openReady(
        player: MediaPlaybackState,
        engine: FakeEngine,
        initial: InitialPlayerState = InitialPlayerState.PLAY,
        durationMs: Long = 10_000,
    ): FakeSession {
        player.openUri("file:///clip.mp4", initial)
        runCurrent()
        engine.last.ready(durationMs = durationMs)
        runCurrent()
        return engine.last
    }

    @Test
    fun bufferedRangesUpdateWhilePausedAndPreserveSeekGaps() =
        contract { player, engine ->
            val session = openReady(player, engine, InitialPlayerState.PAUSE)
            assertFalse(player.isBufferedRangeSupported)
            session.bufferedRanges = emptyList()
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(player.isBufferedRangeSupported)
            assertTrue(player.bufferedRanges.isEmpty())

            session.bufferedRanges = listOf(BufferedRange(-1.0, 2.0), BufferedRange(1.0, 3.0))
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(listOf(BufferedRange(0.0, 3.0)), player.bufferedRanges)

            player.seekToMillis(8_000)
            runCurrent()
            session.listener.onSeekCompleted(8_000)
            session.bufferedRanges = listOf(BufferedRange(7.0, 12.0), BufferedRange(0.0, 3.0))
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(listOf(BufferedRange(0.0, 3.0), BufferedRange(7.0, 10.0)), player.bufferedRanges)
        }

    @Test
    fun replacingFailingAndDisposingSourcesClearTheirRanges() =
        contract { player, engine ->
            val previous = openReady(player, engine)
            previous.bufferedRanges = listOf(BufferedRange(0.0, 9.0))
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(player.bufferedRanges.isNotEmpty())

            player.openUri("next.mp4")
            assertFalse(player.isBufferedRangeSupported)
            assertTrue(player.bufferedRanges.isEmpty())
            runCurrent()
            val next = engine.last
            next.bufferedRanges = listOf(BufferedRange(1.0, 2.0))
            next.ready()
            previous.listener.onReady(MediaInfo(30_000))
            runCurrent()
            assertEquals(next.bufferedRanges, player.bufferedRanges)
            next.listener.onError(SessionErrorKind.Network, "disconnected")
            runCurrent()
            assertFalse(player.isBufferedRangeSupported)
            assertTrue(player.bufferedRanges.isEmpty())

            val last = openReady(player, engine)
            last.bufferedRanges = listOf(BufferedRange(0.0, 1.0))
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(player.isBufferedRangeSupported)
            player.dispose()
            assertFalse(player.isBufferedRangeSupported)
            assertTrue(player.bufferedRanges.isEmpty())
        }

    @Test
    fun openReportsLoadingAtOnceThenMediaWhenReady() =
        contract { player, engine ->
            player.openUri("file:///clip.mp4")
            assertTrue(player.isLoading, "loading as soon as openUri returns")
            assertFalse(player.hasMedia)
            assertFalse(player.isPlaying)
            runCurrent()
            assertEquals("file:///clip.mp4", engine.last.uri)
            engine.last.ready(durationMs = 4_500, width = 640, height = 360)
            runCurrent()
            assertTrue(player.hasMedia)
            assertFalse(player.isLoading)
            assertTrue(player.isPlaying)
            assertEquals(4.5, player.duration)
            assertEquals("00:04", player.durationText)
            assertEquals(640, player.metadata.width)
            assertEquals(640 to 360, player.videoWidth to player.videoHeight)
            assertEquals(listOf("volume:1.0", "rate:1.0", "play"), engine.last.commands)
        }

    @Test
    fun openPausedDoesNotPlay() =
        contract { player, engine ->
            val s = openReady(player, engine, InitialPlayerState.PAUSE)
            assertTrue(player.hasMedia)
            assertFalse(player.isPlaying)
            assertFalse("play" in s.commands)
        }

    @Test
    fun aFailedOpenReportsItsCategory() =
        contract { player, engine ->
            player.openUri("missing.mp4")
            runCurrent()
            engine.last.listener.onError(SessionErrorKind.Source, "no such file")
            runCurrent()
            assertIs<VideoPlayerError.SourceError>(player.error)
            assertFalse(player.isLoading)
            assertFalse(player.hasMedia)
            assertFalse(player.isPlaying)
            assertTrue(engine.last.released, "a failed session is released")
        }

    @Test
    fun anEngineThatThrowsOnOpenIsAnUnknownError() =
        contract { player, engine ->
            engine.throwOnOpen = IllegalStateException("boom")
            player.openUri("x.mp4")
            runCurrent()
            assertIs<VideoPlayerError.UnknownError>(player.error)
            assertFalse(player.isLoading)
        }

    @Test
    fun eventsOfAReplacedSessionAreIgnored() =
        contract { player, engine ->
            player.openUri("a.mp4")
            runCurrent()
            val first = engine.last
            player.openUri("b.mp4")
            runCurrent()
            assertTrue(first.released, "opening again releases the previous session")
            first.listener.onReady(MediaInfo(durationMs = 1))
            first.listener.onError(SessionErrorKind.Network, "late")
            runCurrent()
            assertTrue(player.isLoading, "the stale session moved nothing")
            assertNull(player.error)
            engine.last.ready()
            runCurrent()
            assertTrue(player.hasMedia)
        }

    @Test
    fun openClearsThePreviousError() =
        contract { player, engine ->
            player.openUri("a.mp4")
            runCurrent()
            engine.last.listener.onError(SessionErrorKind.Codec, "nope")
            runCurrent()
            assertIs<VideoPlayerError.CodecError>(player.error)
            player.openUri("b.mp4")
            assertNull(player.error)
        }

    @Test
    fun playBeforeReadyPlaysOnceReady() =
        contract { player, engine ->
            player.openUri("a.mp4", InitialPlayerState.PAUSE)
            player.play()
            assertFalse(player.isPlaying, "nothing plays before the media is there")
            runCurrent()
            engine.last.ready()
            runCurrent()
            assertTrue(player.isPlaying)
            assertTrue("play" in engine.last.commands)
        }

    @Test
    fun playAndPauseUpdateTheStateSynchronously() =
        contract { player, engine ->
            val s = openReady(player, engine)
            player.pause()
            assertFalse(player.isPlaying)
            runCurrent()
            assertEquals("pause", s.commands.last())
            player.play()
            assertTrue(player.isPlaying)
            runCurrent()
            assertEquals("play", s.commands.last())
        }

    @Test
    fun aStormOfCallsCollapsesToTheLastIntent() =
        contract { player, engine ->
            val s = openReady(player, engine)
            val before = s.commands.size
            repeat(500) { i ->
                player.volume = i / 500f
                player.seekTo(i.toFloat())
                if (i % 2 == 0) player.pause() else player.play()
            }
            player.pause()
            player.volume = 0.3f
            player.seekTo(700f)
            runCurrent()
            val issued = s.commands.drop(before)
            assertEquals(listOf("volume:0.3", "pause", "seek:7000"), issued, "only the difference reaches the engine")
            assertFalse(player.isPlaying)
        }

    @Test
    fun volumeIsClampedAppliedAndKeptAcrossSources() =
        contract { player, engine ->
            player.volume = 3f
            assertEquals(1f, player.volume)
            player.volume = -1f
            assertEquals(0f, player.volume)
            player.volume = 0.25f
            val s = openReady(player, engine)
            assertEquals("volume:0.25", s.commands.first())
            player.volume = 0.5f
            runCurrent()
            assertEquals("volume:0.5", s.commands.last())
            val s2 = openReady(player, engine)
            assertEquals("volume:0.5", s2.commands.first())
        }

    @Test
    fun speedIsClampedToTheSupportedRange() =
        contract { player, engine ->
            player.playbackSpeed = 10f
            assertEquals(MAX_PLAYBACK_SPEED, player.playbackSpeed)
            player.playbackSpeed = 0f
            assertEquals(MIN_PLAYBACK_SPEED, player.playbackSpeed)
            val s = openReady(player, engine)
            assertTrue("rate:${MIN_PLAYBACK_SPEED}" in s.commands)
        }

    @Test
    fun seekMovesTheSliderAtOnceAndHoldsPositionUntilTheEngineLands() =
        contract { player, engine ->
            val s = openReady(player, engine, durationMs = 10_000)
            player.seekTo(500f)
            assertEquals(500f, player.sliderPos)
            assertEquals(5.0, player.currentTime)
            runCurrent()
            assertEquals("seek:5000", s.commands.last())
            s.positionMs = 1_000 // the engine has not moved yet
            advanceTimeBy(POSITION_TICK_MS * 3)
            runCurrent()
            assertEquals(500f, player.sliderPos, "no jump back while the seek is pending")
            s.listener.onSeekCompleted(4_967) // landed a frame early
            runCurrent()
            assertEquals(5.0, player.currentTime, "the position after a seek is the one asked for")
            s.positionMs = 5_100
            advanceTimeBy(POSITION_TICK_MS + 1)
            runCurrent()
            assertEquals(510f, player.sliderPos)
        }

    @Test
    fun oneCompletionEndsABurstOfSeeks() =
        contract { player, engine ->
            val s = openReady(player, engine, durationMs = 10_000)
            player.seekTo(100f)
            runCurrent()
            player.seekTo(800f)
            runCurrent()
            assertEquals(2, s.commands.count { it.startsWith("seek") })
            s.listener.onSeekCompleted(8_000) // the engine coalesced both
            s.positionMs = 8_300
            advanceTimeBy(POSITION_TICK_MS + 1)
            runCurrent()
            assertEquals(830f, player.sliderPos, "the position moves again")
        }

    @Test
    fun anOlderSeekLandingNeverOverwritesANewerOne() =
        contract { player, engine ->
            val s = openReady(player, engine, InitialPlayerState.PAUSE, durationMs = 10_000)
            player.seekTo(900f)
            runCurrent() // seek to 9 s applied
            player.seekTo(100f) // the user moved on; not applied yet
            s.listener.onSeekCompleted(9_000) // the old one lands first
            runCurrent()
            assertEquals(1.0, player.currentTime, "the newer target holds")
            s.listener.onSeekCompleted(1_000)
            runCurrent()
            assertEquals(1.0, player.currentTime)
            assertEquals("seek:1000", s.commands.last())
        }

    @Test
    fun anUnansweredSeekStopsHoldingThePositionBack() =
        contract { player, engine ->
            val s = openReady(player, engine, durationMs = 10_000)
            player.seekTo(500f)
            runCurrent()
            s.positionMs = 6_000
            advanceTimeBy(POSITION_TICK_MS * 10)
            runCurrent()
            assertEquals(500f, player.sliderPos, "held while the seek may still land")
            advanceTimeBy(POSITION_TICK_MS * 25)
            runCurrent()
            assertEquals(600f, player.sliderPos, "released after 3 s without an answer")
        }

    @Test
    fun aSliderSeekLandsOnTheNearestMillisecond() =
        contract { player, engine ->
            val s = openReady(player, engine, durationMs = 60_000)
            player.seekTo((0.5 / 60.0 * 1000).toFloat()) // a Float product truncated gives 499
            assertEquals(0.5, player.currentTime, "the position is the target at once")
            runCurrent()
            assertEquals("seek:500", s.commands.last(), "the start of frame 15 at 30 fps, not frame 14")
            s.listener.onSeekCompleted(500)
            runCurrent()
            assertEquals(0.5, player.currentTime, "and does not move when the seek completes")
        }

    @Test
    fun seekIsClampedAndIgnoredWithoutMedia() =
        contract { player, engine ->
            player.seekTo(300f)
            assertEquals(0f, player.sliderPos, "no media, no seek")
            val s = openReady(player, engine)
            player.seekTo(5_000f)
            runCurrent()
            assertEquals(1000f, player.sliderPos)
            assertEquals("seek:10000", s.commands.last())
        }

    @Test
    fun aPausedPositionNeverMoves() =
        contract { player, engine ->
            val s = openReady(player, engine, durationMs = 10_000)
            s.positionMs = 2_000
            advanceTimeBy(POSITION_TICK_MS + 1)
            runCurrent()
            player.pause()
            runCurrent()
            s.positionMs = 2_040 // the engine settles a frame later
            advanceTimeBy(POSITION_TICK_MS * 3)
            runCurrent()
            assertEquals(2.04, player.currentTime, "the settled position")
            s.positionMs = 2_500 // a drifting engine clock while paused
            advanceTimeBy(POSITION_TICK_MS * 20)
            runCurrent()
            assertEquals(2.04, player.currentTime, "then nothing moves while paused")
        }

    @Test
    fun pausedThePositionIsTheFrameOnScreen() =
        contract { player, engine ->
            val s = openReady(player, engine, durationMs = 10_000)
            s.positionMs = 2_050 // the audio clock
            s.displayedFrameMs = 2_034 // frame 61 is what the user sees
            player.pause()
            runCurrent()
            advanceTimeBy(POSITION_TICK_MS * 3)
            runCurrent()
            assertEquals(2.034, player.currentTime)
        }

    @Test
    fun aPausedSeekReportsItsTargetExactly() =
        contract { player, engine ->
            val s = openReady(player, engine, InitialPlayerState.PAUSE, durationMs = 6_000)
            player.seekTo(2_500f / 6f)
            runCurrent()
            s.listener.onSeekCompleted(2_466)
            s.positionMs = 2_466
            advanceTimeBy(POSITION_TICK_MS * 10)
            runCurrent()
            assertEquals(2.5, player.currentTime, 0.0005)
        }

    @OptIn(dev.nucleusframework.mediaplayer.InternalMediaPlayerApi::class)
    @Test
    fun theTraceRecordsEveryDiscreteChangeOnce() =
        contract { player, engine ->
            val trace = mutableListOf<dev.nucleusframework.mediaplayer.PlayerTrace>()
            player.traceObserver = { trace += it }
            val s = openReady(player, engine)
            s.listener.onEnded()
            runCurrent()
            val states =
                trace.map {
                    if (it is dev.nucleusframework.mediaplayer.PlayerTrace.State) {
                        "${it.hasMedia}/${it.isLoading}/${it.isPlaying}"
                    } else {
                        it
                            .toString()
                    }
                }
            assertEquals(listOf("false/true/false", "true/false/true", "true/false/false", "Ended"), states)
        }

    @Test
    fun theEndStopsOnceAndCallsBackOnce() =
        contract { player, engine ->
            val s = openReady(player, engine)
            var ended = 0
            player.onPlaybackEnded = { ended++ }
            s.listener.onEnded()
            s.listener.onEnded()
            runCurrent()
            assertEquals(1, ended)
            assertFalse(player.isPlaying)
            assertEquals(1000f, player.sliderPos)
            assertEquals(player.duration, player.currentTime)
            assertEquals("pause", s.commands.last())
        }

    @Test
    fun playAfterTheEndStartsOver() =
        contract { player, engine ->
            val s = openReady(player, engine)
            s.listener.onEnded()
            runCurrent()
            player.play()
            runCurrent()
            assertEquals(listOf("seek:0", "play"), s.commands.takeLast(2))
            assertTrue(player.isPlaying)
            assertEquals(0f, player.sliderPos)
        }

    @Test
    fun loopingRestartsAndCallsOnRestart() =
        contract { player, engine ->
            val s = openReady(player, engine)
            player.loop = true
            var restarts = 0
            var ended = 0
            player.onRestart = { restarts++ }
            player.onPlaybackEnded = { ended++ }
            s.listener.onEnded()
            runCurrent()
            assertEquals(1, restarts)
            assertEquals(0, ended)
            assertTrue(player.isPlaying)
            assertEquals(listOf("seek:0", "play"), s.commands.takeLast(2))
        }

    @Test
    fun aNativeLoopIsDelegatedAndReportedTheSameWay() =
        contract { player, engine ->
            player.openUri("a.mp4")
            runCurrent()
            val s = engine.last
            s.loopsNatively = true
            s.ready()
            runCurrent()
            var restarts = 0
            player.onRestart = { restarts++ }
            player.loop = true
            runCurrent()
            assertEquals("looping:true", s.commands.last())
            s.positionMs = 9_900
            advanceTimeBy(POSITION_TICK_MS + 1)
            runCurrent()
            s.listener.onLooped()
            runCurrent()
            assertEquals(1, restarts)
            assertEquals(0.0, player.currentTime)
            assertTrue(player.isPlaying)
            assertFalse(s.commands.any { it.startsWith("seek") }, "no seek: the engine loops itself")
            player.loop = false
            runCurrent()
            assertEquals("looping:false", s.commands.last())
        }

    @Test
    fun stopRewindsPausesAndKeepsTheMedia() =
        contract { player, engine ->
            val s = openReady(player, engine)
            player.seekTo(400f)
            player.stop()
            assertFalse(player.isPlaying)
            assertEquals(0f, player.sliderPos)
            assertTrue(player.hasMedia)
            runCurrent()
            assertEquals(listOf("pause", "seek:0"), s.commands.takeLast(2))
        }

    @Test
    fun restartAfterTheEndPlaysFromTheStart() =
        contract { player, engine ->
            val s = openReady(player, engine)
            s.listener.onEnded()
            runCurrent()
            player.restart()
            runCurrent()
            assertTrue(player.isPlaying)
            assertEquals("play", s.commands.last())
            assertTrue("seek:0" in s.commands)
        }

    @Test
    fun aPauseByTheEngineIsReflectedAndStays() =
        contract { player, engine ->
            val s = openReady(player, engine)
            s.listener.onPausedByEngine()
            runCurrent()
            assertFalse(player.isPlaying)
            player.play()
            runCurrent()
            assertTrue(player.isPlaying)
            assertEquals("play", s.commands.last())
        }

    @Test
    fun bufferingIsLoading() =
        contract { player, engine ->
            val s = openReady(player, engine)
            s.listener.onBuffering(true)
            runCurrent()
            assertTrue(player.isLoading)
            assertTrue(player.isPlaying, "buffering does not pause")
            s.listener.onBuffering(false)
            runCurrent()
            assertFalse(player.isLoading)
        }

    @Test
    fun positionIsPublishedWhilePlayingButNotWhileDragging() =
        contract { player, engine ->
            val s = openReady(player, engine, durationMs = 20_000)
            s.positionMs = 5_000
            advanceTimeBy(POSITION_TICK_MS + 1)
            runCurrent()
            assertEquals(250f, player.sliderPos)
            assertEquals("00:05", player.positionText)
            player.seekStart(900f)
            s.positionMs = 6_000
            advanceTimeBy(POSITION_TICK_MS * 2)
            runCurrent()
            assertEquals(900f, player.sliderPos, "a drag owns the slider")
            player.seekFinished()
            runCurrent()
            assertEquals("seek:18000", s.commands.last())
            assertFalse(player.userDragging)
        }

    @Test
    fun anUnboundedStreamKeepsTheSliderAtZeroAndIgnoresSeeks() =
        contract { player, engine ->
            val s = openReady(player, engine, durationMs = 0)
            s.positionMs = 42_000
            advanceTimeBy(POSITION_TICK_MS + 1)
            runCurrent()
            assertEquals(0f, player.sliderPos)
            assertEquals(42.0, player.currentTime)
            player.seekTo(500f)
            player.seekToMillis(10_000)
            // Ignored at once too: neither the slider nor the position moves.
            assertEquals(0f, player.sliderPos)
            assertEquals(42.0, player.currentTime)
            runCurrent()
            assertFalse(s.commands.any { it.startsWith("seek") })
        }

    @Test
    fun aLiveStreamSeeksWithinItsWindow() =
        contract { player, engine ->
            val s = openReady(player, engine, durationMs = 0)
            s.seekableMs = 0L..6_000L
            s.positionMs = 5_000
            advanceTimeBy(POSITION_TICK_MS + 1)
            runCurrent()
            assertTrue(player.isLive)
            assertEquals(0L to 6_000L, player.seekableStartMs to player.seekableEndMs)
            player.seekToMillis(1_200)
            assertEquals(1_200L, player.positionMs)
            assertEquals(200f, player.sliderPos)
            runCurrent()
            assertTrue("seek:1200" in s.commands, s.commands.toString())
            player.seekTo(500f)
            runCurrent()
            assertTrue("seek:3000" in s.commands, "the slider spans the window: ${s.commands}")
            player.seekToMillis(60_000)
            runCurrent()
            assertTrue("seek:6000" in s.commands, "clamped to the live edge: ${s.commands}")
        }

    @Test
    fun anErrorDuringPlaybackDropsTheMedia() =
        contract { player, engine ->
            val s = openReady(player, engine)
            s.listener.onError(SessionErrorKind.Network, "connection reset")
            runCurrent()
            assertIs<VideoPlayerError.NetworkError>(player.error)
            assertFalse(player.hasMedia)
            assertFalse(player.isPlaying)
            assertTrue(s.released)
            player.clearError()
            assertNull(player.error)
        }

    @Test
    fun videoSizeChangesUpdateTheVideoSize() =
        contract { player, engine ->
            val s = openReady(player, engine)
            s.listener.onVideoSize(1080, 1920)
            runCurrent()
            assertEquals(1080 to 1920, player.videoWidth to player.videoHeight)
            assertEquals(1920, player.metadata.height)
        }

    @Test
    fun audioOnlyMediaHasNoVideoSize() =
        contract { player, engine ->
            player.openUri("a.m4a")
            runCurrent()
            engine.last.listener.onReady(MediaInfo(durationMs = 1_000, hasAudio = true))
            runCurrent()
            assertTrue(player.hasMedia)
            assertNull(player.metadata.width)
            assertEquals(0 to 0, player.videoWidth to player.videoHeight)
        }

    @Test
    fun disposeReleasesOnceAndSilencesEverything() =
        contract { player, engine ->
            val s = openReady(player, engine)
            var ended = 0
            player.onPlaybackEnded = { ended++ }
            player.dispose()
            player.dispose()
            assertFalse(player.isPlaying)
            runCurrent()
            assertTrue(s.released)
            player.play()
            player.seekTo(100f)
            player.openUri("again.mp4")
            s.listener.onEnded()
            runCurrent()
            assertEquals(0, ended)
            assertEquals(1, engine.sessions.size, "no open after dispose")
        }

    @Test
    fun commandsQueuedBeforeDisposeNeverReachAReleasedSession() =
        contract { player, engine ->
            val s = openReady(player, engine)
            player.pause()
            player.seekTo(10f)
            player.dispose()
            runCurrent() // FakeSession throws on a command after release
            assertTrue(s.released)
        }

    @Test
    fun assetsResolveThroughTheEngine() =
        contract { player, engine ->
            player.openAsset("intro.mp4")
            runCurrent()
            assertEquals("asset:///intro.mp4", engine.last.uri)
            assertFailsWith<UnsupportedOperationException> { player.openAsset("missing.mp4") }
        }

    @Test
    fun millisecondSeeksLandExactlyAndClamp() =
        contract { player, engine ->
            val s = openReady(player, engine)
            player.seekToMillis(1_234)
            assertEquals(1_234, player.positionMs)
            runCurrent()
            assertTrue("seek:1234" in s.commands, s.commands.toString())
            s.listener.onSeekCompleted(1_200)
            runCurrent()
            assertEquals(1_234, player.positionMs)
            player.seekToMillis(Long.MAX_VALUE)
            runCurrent()
            assertTrue("seek:${player.durationMs}" in s.commands, s.commands.toString())
        }
}
