package dev.nucleusframework.mediaplayer.conformance

import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import dev.nucleusframework.mediaplayer.loadVideoThumbnail
import kotlin.time.TimeSource

/**
 * [loadVideoThumbnail]: frames of `colors-6s.mp4` (320x240), from a file and over HTTP, decoded
 * apart from any player: the frame containing each target, fitted to 160 px.
 */
internal val thumbnailScenarios: List<PlayerConformance.Scenario> =
    listOf(PlayerConformance.Scenario("thumbnail-frame-exact") { thumbnailFrameExact() })

private const val THUMBNAIL_SIZE = 160
private const val THUMBNAIL_BUDGET_MS = 1_500L

/** No frame decoder of ours on the Apple platforms yet. */
private val ConformanceHost.decodesThumbnails: Boolean get() = platform != "macos" && !platform.startsWith("ios")

private suspend fun Conformance.thumbnailFrameExact() {
    if (!host.decodesThumbnails) return skip("no thumbnails on ${host.platform} yet")
    val sources = listOfNotNull(host.fixtureUri("colors-6s.mp4"), host.httpFixtureUri("colors-6s.mp4"))
    for (uri in sources) {
        for (target in listOf(0.5, 2.5, 4.533, 5.9, 3.0333)) {
            val mark = TimeSource.Monotonic.markNow()
            val image =
                loadVideoThumbnail(uri, (target * 1000).toLong(), THUMBNAIL_SIZE)
                    ?: error("no thumbnail of $uri at ${ms(target)}")
            metric("thumbnail", mark.elapsedNow().inWholeMilliseconds, THUMBNAIL_BUDGET_MS)
            check(image.width == THUMBNAIL_SIZE && image.height == THUMBNAIL_SIZE * 3 / 4) {
                "fitted to $THUMBNAIL_SIZE px with its aspect: ${image.width}x${image.height}"
            }
            val pixels = image.toPixelMap()
            val frame =
                DisplayedVideo { fx, fy ->
                    val x = (fx * image.width).toInt().coerceIn(0, image.width - 1)
                    val y = (fy * image.height).toInt().coerceIn(0, image.height - 1)
                    pixels[x, y].toArgb() and 0xFFFFFF
                }.frameIndex()
            check(
                frame == frameAt(target),
            ) { "thumbnail of ${ms(target)} ($uri): frame $frame, expected ${frameAt(target)}" }
        }
    }
}
