package dev.nucleusframework.mediaplayer.conformance

import dev.nucleusframework.mediaplayer.VideoPlayerState
import kotlin.math.roundToInt

/**
 * What a platform's conformance runner provides to [PlayerConformance]: real players shown on
 * screen, the shared fixtures (`media-player/fixtures/`), and a read-back of the pixels the
 * player actually displays. The scenarios themselves are the same on every platform.
 */
interface ConformanceHost {
    /** A short platform name for the report, e.g. `windows`, `android-31`, `wasm-browser`. */
    val platform: String

    /** How [fixture] (a file name in `media-player/fixtures/`) is opened on this platform. */
    fun fixtureUri(fixture: String): String

    /** A URI that answers HTTP 404. */
    val notFoundUri: String?

    /** A URI whose host refuses the connection. */
    val refusedUri: String?

    /** [fixture] over HTTP (HLS needs it), or null when the runner has no server. */
    fun httpFixtureUri(fixture: String): String? = null

    /**
     * Makes the HTTP fixture server answer every request with 503 while [offline] (the network
     * gone, for the offline scenarios); false when the runner cannot.
     */
    suspend fun setServerOffline(offline: Boolean): Boolean = false

    /** [fixture]'s bytes (for an app's own data source), or null when the runner cannot read them. */
    suspend fun fixtureBytes(fixture: String): ByteArray? = null

    /** The codecs the engine is told to treat as missing (`NUCLEUS_MEDIA_MISSING_CODECS`, Windows). */
    val simulatedMissingCodecs: Set<String> get() = emptySet()

    /** Whether the server answers `/auth/<fixture>` only with [AUTH_HEADER]: [AUTH_TOKEN] (403 otherwise). */
    val checksHeaders: Boolean get() = false

    /** The platform's media session as the system sees it, or null when no test can drive it. */
    suspend fun systemSession(): SystemSessionProbe? = null

    /** A player rendered in a visible `VideoPlayerSurface` (`ContentScale.Fit`) until [release]. */
    suspend fun createPlayer(): VideoPlayerState

    /**
     * Throws [player]'s `VideoPlayerSurface` away and composes a new one for the same state (a
     * screen left and come back to, a list item recycled); false when the platform has no
     * composition to do it in.
     */
    suspend fun remount(player: VideoPlayerState): Boolean

    /** Removes the surface and disposes [player]. */
    suspend fun release(player: VideoPlayerState)

    /**
     * What [player]'s surface shows now, read back from the screen (or, where the platform
     * cannot, from the decoder: say so in [readBack]); null when there is nothing to read yet.
     */
    suspend fun displayedVideo(player: VideoPlayerState): DisplayedVideo?

    /** How [displayedVideo] reads (`screen`, `decoder`), or null when the platform cannot read back at all. */
    val readBack: String?
}

/** A captured frame, addressed in the video's own coordinates (0..1 across its width and height). */
fun interface DisplayedVideo {
    /** RGB (no alpha) at ([fx], [fy]) of the video picture. */
    fun pixel(
        fx: Float,
        fy: Float,
    ): Int
}

/**
 * A capture of a surface [width] × [height] showing a video of [aspect] with `ContentScale.Fit`
 * (centred, letterboxed), read through [pixelAt] in capture pixels.
 */
fun fittedVideo(
    width: Int,
    height: Int,
    aspect: Float,
    pixelAt: (x: Int, y: Int) -> Int,
): DisplayedVideo {
    val surfaceAspect = width.toFloat() / height
    val (w, h) = if (aspect > surfaceAspect) width.toFloat() to width / aspect else height * aspect to height.toFloat()
    val left = (width - w) / 2f
    val top = (height - h) / 2f
    return DisplayedVideo { fx, fy ->
        val x = (left + fx * w).roundToInt().coerceIn(0, width - 1)
        val y = (top + fy * h).roundToInt().coerceIn(0, height - 1)
        pixelAt(x, y) and 0xFFFFFF
    }
}

/** Frame rate of every video fixture. */
const val FIXTURE_FPS: Int = 30

/** Colour of each one-second segment of the fixtures, in order (see `gen_fixtures.cpp`). */
val FIXTURE_SEGMENTS: List<Int> = listOf(0xFF0000, 0x00FF00, 0x0000FF, 0xFFFF00, 0xFF00FF, 0x00FFFF)

private const val FRAME_BITS = 11
private const val FRAME_BLOCKS = FRAME_BITS + 1
private const val BAND_CENTRE_Y = 0.875f
private const val SEGMENT_Y = 0.375f

/**
 * The frame number the fixture painted in its bottom band (see `gen_fixtures.cpp`), or null when
 * the band does not read cleanly (no picture yet, a blended frame): its parity block disagrees or
 * a block is neither black nor white.
 */
fun DisplayedVideo.frameIndex(): Int? {
    var frame = 0
    var parity = 1 // odd parity: an all-black band is rejected
    for (block in 0 until FRAME_BLOCKS) {
        val rgb = pixel((block + 0.5f) / FRAME_BLOCKS, BAND_CENTRE_Y)
        val luma = ((rgb shr 16 and 0xFF) * 299 + (rgb shr 8 and 0xFF) * 587 + (rgb and 0xFF) * 114) / 1000
        val bit =
            when {
                luma > 170 -> 1
                luma < 85 -> 0
                else -> return null
            }
        if (block < FRAME_BITS) {
            frame = frame or (bit shl block)
            parity = parity xor bit
        } else if (bit != parity) {
            return null
        }
    }
    return frame
}

/** The fixture segment (index in [FIXTURE_SEGMENTS]) shown above the band, or -1. */
fun DisplayedVideo.segment(): Int = segmentOf(pixel(0.5f, SEGMENT_Y))

/** The fixture segment [rgb] shows, or -1 when it is none of them. */
fun segmentOf(rgb: Int): Int {
    var best = -1
    var bestDistance = Int.MAX_VALUE
    FIXTURE_SEGMENTS.forEachIndexed { i, s ->
        val dr = (rgb shr 16 and 0xFF) - (s shr 16 and 0xFF)
        val dg = (rgb shr 8 and 0xFF) - (s shr 8 and 0xFF)
        val db = (rgb and 0xFF) - (s and 0xFF)
        val d = dr * dr + dg * dg + db * db
        if (d < bestDistance) {
            bestDistance = d
            best = i
        }
    }
    return if (bestDistance < 100 * 100) best else -1
}

/** The header a runner's server requires for `/auth/<fixture>` ([ConformanceHost.checksHeaders]). */
const val AUTH_HEADER: String = "X-Nucleus-Token"

/** [AUTH_HEADER]'s value. */
const val AUTH_TOKEN: String = "conformance"

/** The path prefix of the fixtures served only with [AUTH_HEADER]. */
const val AUTH_PREFIX: String = "auth/"

/** Signed aliases for the same extensionless endpoint, served as opaque bytes by the fixture servers. */
const val SIGNED_HLS: String = "manifest?sig=hls%2Ftest"
const val SIGNED_DASH: String = "manifest?sig=dash%2Ftest"

fun fixtureFileFor(target: String): String =
    when (target) {
        SIGNED_HLS -> "hls.m3u8"
        SIGNED_DASH -> "dash.mpd"
        else -> target.substringBefore('?')
    }

/** The `Content-Type` a runner's fixture server answers for [name]. */
fun fixtureMimeType(name: String): String =
    when (name.substringBefore('?').substringAfterLast('.').lowercase()) {
        "manifest" -> "application/octet-stream"
        "m4a" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        "wmv" -> "video/x-ms-wmv"
        "mkv" -> "video/x-matroska"
        "m3u8" -> "application/vnd.apple.mpegurl"
        "m4s" -> "video/iso.segment"
        "vtt" -> "text/vtt"
        "mpd" -> "application/dash+xml"
        else -> "video/mp4"
    }

/** Whether [name] (a file of `media-player/fixtures/`) is a media fixture a runner must serve. */
fun isFixture(name: String): Boolean =
    name.substringAfterLast('.').lowercase() in
        setOf("mp4", "m4a", "mp3", "flac", "wav", "wmv", "mkv", "m3u8", "m4s", "vtt", "mpd", "ism")
