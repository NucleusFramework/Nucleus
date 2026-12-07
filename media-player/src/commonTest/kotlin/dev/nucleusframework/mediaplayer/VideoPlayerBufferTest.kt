package dev.nucleusframework.mediaplayer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class VideoPlayerBufferTest {
    @Test
    fun unsupportedPreviewHasNoBufferIndicator() {
        val state: VideoPlayerState = PreviewableVideoPlayerState()
        assertFalse(state.isBufferedRangeSupported)
        assertEquals(emptyList(), state.bufferedRanges)
        assertEquals(0f, state.bufferedPercentage)
        assertEquals(0f, state.bufferedSliderPos)
    }

    @Test
    fun seekBarUsesTheEndOfTheSpanContainingThePlayhead() {
        val preview = PreviewableVideoPlayerState(currentTime = 5.0, duration = 10.0)
        preview.isBufferedRangeSupported = true
        preview.bufferedRanges = listOf(BufferedRange(0.0, 2.0), BufferedRange(4.0, 7.0))
        val state: VideoPlayerState = preview
        assertEquals(70f, state.bufferedPercentage)
        assertEquals(700f, state.bufferedSliderPos)
        preview.bufferedRanges = listOf(BufferedRange(0.0, 2.0), BufferedRange(8.0, 9.0))
        assertEquals(50f, state.bufferedPercentage)
        assertEquals(500f, state.bufferedSliderPos)
    }
}
