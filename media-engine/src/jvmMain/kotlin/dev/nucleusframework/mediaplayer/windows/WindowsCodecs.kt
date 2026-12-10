package dev.nucleusframework.mediaplayer.windows

import dev.nucleusframework.mediaplayer.CodecRemedy
import dev.nucleusframework.mediaplayer.VideoFrame
import dev.nucleusframework.mediaplayer.util.TaggedLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val logger = TaggedLogger("WindowsCodecs")

/**
 * The Microsoft Store extensions that add a codec to Media Foundation, offered by a
 * [dev.nucleusframework.mediaplayer.VideoPlayerError.CodecError] when the machine has no decoder
 * for it (found with `MFTEnumEx`; `NUCLEUS_MEDIA_MISSING_CODECS` simulates a missing one).
 */
internal object WindowsCodecs {
    private class Extension(
        val name: String,
        val productId: String,
        val isFree: Boolean,
    )

    private val vp9 = Extension("VP9 Video Extensions", "9N4D0MSMP0PT", true)
    private val webMedia = Extension("Web Media Extensions", "9N5TDP8VCMHS", true)

    // The free HEVC package (for devices whose manufacturer licensed it) first: the Store says on its
    // page whether this machine may have it, the paid one is the fallback.
    private val extensions: Map<String, List<Extension>> =
        mapOf(
            "HEVC" to
                listOf(
                    Extension("HEVC Video Extensions from Device Manufacturer", "9N4WGH0Z6VHQ", true),
                    Extension("HEVC Video Extensions", "9NMZLZ57R3T7", false),
                ),
            "AV1" to listOf(Extension("AV1 Video Extension", "9MVZQVXJBQ9V", true)),
            "VP9" to listOf(vp9),
            "VP8" to listOf(vp9),
            "MPEG-2" to listOf(Extension("MPEG-2 Video Extension", "9N95Q1ZZPMH4", true)),
            "Vorbis" to listOf(webMedia),
            "Theora" to listOf(webMedia),
        )

    /** What to install for [codec], best first; empty when the machine decodes it or no extension adds it. */
    fun remedies(codec: String): List<CodecRemedy> {
        val candidates = extensions[codec] ?: return emptyList()
        if (runCatching { WindowsMediaBridge.nHasCodec(codec) }.getOrDefault(true)) return emptyList()
        return candidates.map { e ->
            CodecRemedy(codec, e.name, e.isFree, "ms-windows-store://pdp/?ProductId=${e.productId}") { target ->
                withContext(Dispatchers.IO) {
                    runCatching { WindowsMediaBridge.nOpenUri(target) }
                        .onFailure { logger.w { "cannot open $target: $it" } }
                        .getOrDefault(false)
                }
            }
        }
    }

    /**
     * The first codec of [uri] the machine cannot decode that an extension adds, else the first it
     * cannot decode at all; null when nothing is missing or the source cannot be read.
     */
    fun missingCodec(uri: String): String? {
        val missing = runCatching { WindowsMediaBridge.nMissingCodecs(uri) }.getOrNull()?.toList().orEmpty()
        return missing.firstOrNull { it in extensions } ?: missing.firstOrNull()
    }
}

/** `[width, height, ARGB pixels…]` from a native capture. */
internal fun IntArray.toVideoFrame(): VideoFrame? {
    if (size < 2) return null
    val w = this[0]
    val h = this[1]
    if (w <= 0 || h <= 0 || size != 2 + w * h) return null
    return VideoFrame(w, h, copyOfRange(2, size))
}
