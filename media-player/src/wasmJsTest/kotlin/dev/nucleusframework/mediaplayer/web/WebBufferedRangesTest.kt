@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package dev.nucleusframework.mediaplayer.web

import dev.nucleusframework.mediaplayer.InitialPlayerState
import dev.nucleusframework.mediaplayer.createVideoPlayerState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

class WebBufferedRangesTest {
    @Test
    fun seekBarFollowsTheBufferedSpanOnEitherSideOfAGap() =
        runTest {
            withContext(Dispatchers.Default) {
                val player = createVideoPlayerState()
                var sourceError: String? = null
                val url = gappedMediaSource { sourceError = it }
                try {
                    player.openUri(url, InitialPlayerState.PAUSE)
                    withTimeout(15.seconds) {
                        while (player.bufferedRanges.none { 5.0 in it }) {
                            sourceError?.let { fail(it) }
                            player.error?.let { fail(it.toString()) }
                            delay(50)
                        }
                    }
                    val ranges = player.bufferedRanges
                    assertTrue(player.isBufferedRangeSupported)
                    assertEquals(2, ranges.size)
                    assertTrue(1.0 in ranges.first())
                    assertTrue(ranges.none { 3.0 in it })
                    for ((position, end) in listOf(1.0 to ranges.first().end, 3.0 to 3.0, 5.0 to ranges.last().end)) {
                        player.seekTo((position / player.duration * 1000).toFloat())
                        val expected = (end / player.duration * 1000).toFloat()
                        assertEquals(expected, player.bufferedSliderPos, 0.01f, "buffer indicator at $position")
                    }
                } finally {
                    player.dispose()
                    revokeMediaSource(url)
                }
            }
        }
}

/** The first and third two-second segments leave a real hole in HTMLMediaElement.buffered. */
@Suppress("UnusedParameter")
private fun gappedMediaSource(onError: (String) -> Unit): String =
    js(
        """(function () {
            const media = new MediaSource();
            media.addEventListener('sourceopen', async function () {
                try {
                    const buffer = media.addSourceBuffer('video/mp4; codecs="avc1.42c014,mp4a.40.2"');
                    media.duration = 6;
                    for (const name of ['hls-init.mp4', 'hls-0.m4s', 'hls-2.m4s']) {
                        const response = await fetch('/fixtures/' + name);
                        if (!response.ok) throw Error(name + ' returned ' + response.status);
                        const bytes = await response.arrayBuffer();
                        await new Promise(function (resolve, reject) {
                            buffer.addEventListener('updateend', resolve, {once: true});
                            buffer.onerror = () => reject(Error('Could not append ' + name));
                            buffer.appendBuffer(bytes);
                        });
                    }
                    media.endOfStream();
                } catch (e) { onError(String(e)); }
            }, {once: true});
            return URL.createObjectURL(media);
        })()""",
    )

@Suppress("UnusedParameter")
private fun revokeMediaSource(url: String): Unit = js("URL.revokeObjectURL(url)")
