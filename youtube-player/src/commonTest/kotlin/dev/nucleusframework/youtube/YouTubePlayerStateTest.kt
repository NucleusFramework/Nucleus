package dev.nucleusframework.youtube

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class YouTubePlayerStateTest {
    private val sent = mutableListOf<String>()

    private fun attached(state: YouTubePlayerState = YouTubePlayerState()): YouTubePlayerState =
        state.apply {
            attach { script, _ ->
                sent +=
                    script.removePrefix("window.nucleusYouTube && window.nucleusYouTube.")
            }
        }

    @Test
    fun commandsWaitForReadyThenReplayTheWantedState() {
        val state = attached()
        state.load("dQw4w9WgXcQ", startSeconds = 12.0, autoplay = false)
        state.volume = 0.5f
        state.play()
        assertTrue(sent.isEmpty())

        state.onPageMessage("""{"type":"ready"}""")

        assertTrue(state.isReady)
        assertEquals(
            listOf("volume(50);", "mute(false);", "rate(1.0);", "load(\"dQw4w9WgXcQ\", 12.0, true);"),
            sent,
        )
    }

    @Test
    fun anInitialVideoIsOnlyCuedWithoutAutoplay() {
        attached(YouTubePlayerState("dQw4w9WgXcQ")).onPageMessage("""{"type":"ready"}""")
        assertEquals("load(\"dQw4w9WgXcQ\", 0.0, false);", sent.last())
    }

    @Test
    fun aNewPageResumesWherePlaybackWas() {
        val state = attached(YouTubePlayerState("dQw4w9WgXcQ", autoplay = true))
        state.onPageMessage("""{"type":"ready"}""")
        state.onPageMessage("""{"type":"progress","t":42.5,"d":212,"b":0.3}""")
        state.detach()
        sent.clear()

        attached(state).onPageMessage("""{"type":"ready"}""")

        assertEquals("load(\"dQw4w9WgXcQ\", 42.5, true);", sent.last())
        assertEquals(212.0, state.duration)
    }

    @Test
    fun endedLoopsOrReports() {
        var ended = 0
        val state = attached().apply { onPlaybackEnded = { ended++ } }
        state.onPageMessage("""{"type":"ready"}""")
        sent.clear()

        state.loop = true
        state.onPageMessage("""{"type":"state","s":0}""")
        assertEquals(listOf("seek(0);", "play();"), sent)
        assertEquals(0, ended)

        state.loop = false
        state.onPageMessage("""{"type":"state","s":0}""")
        assertEquals(1, ended)
        assertEquals(YouTubePlaybackState.ENDED, state.playbackState)
    }

    @Test
    fun errorsAreMappedAndClearedByLoad() {
        val state = attached()
        state.onPageMessage("""{"type":"error","c":150}""")
        assertEquals(YouTubePlayerError.NOT_EMBEDDABLE, state.error)
        state.load("dQw4w9WgXcQ")
        assertNull(state.error)
    }

    @Test
    fun malformedMessagesAreIgnored() {
        val state = attached()
        state.onPageMessage("not json")
        state.onPageMessage("""{"type":"progress","t":"x"}""")
        assertFalse(state.isReady)
        assertEquals(0.0, state.currentTime)
    }

    @Test
    fun videoIdsAreFoundInUrls() {
        val id = "dQw4w9WgXcQ"
        listOf(
            id,
            "https://www.youtube.com/watch?v=$id",
            "https://www.youtube.com/watch?feature=share&v=$id&t=10",
            "https://youtu.be/$id?si=abc",
            "youtube.com/shorts/$id",
            "https://m.youtube.com/embed/$id",
            "https://www.youtube-nocookie.com/embed/$id",
        ).forEach { assertEquals(id, youTubeVideoId(it), it) }
        assertNull(youTubeVideoId("https://example.com/watch?v=$id"))
        assertNull(youTubeVideoId("short"))
    }

    @Test
    fun originIsAValidHost() {
        assertEquals("https://dev.nucleusframework.lab", originOf("dev.nucleusframework.lab"))
        assertEquals("https://my-app", originOf("My App"))
        assertEquals("https://nucleus-app", originOf(".."))
    }
}
