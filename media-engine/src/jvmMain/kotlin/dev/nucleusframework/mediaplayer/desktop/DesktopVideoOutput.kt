package dev.nucleusframework.mediaplayer.desktop

import dev.nucleusframework.mediaplayer.InternalMediaPlayerApi
import java.io.File
import java.net.URI

/** A GPU texture a desktop engine decodes into, shared with the compositor without a CPU copy. */
@InternalMediaPlayerApi
public sealed interface NativeVideoTexture {
    /** Width in pixels. */
    public val width: Int

    /** Height in pixels. */
    public val height: Int

    /** Windows: an RGBA D3D11 texture with a keyed mutex, opened through its shared handle. */
    public data class D3D11Shared(
        val sharedHandle: Long,
        override val width: Int,
        override val height: Int,
    ) : NativeVideoTexture

    /** macOS: an `IOSurfaceRef`, valid only for the duration of [DesktopVideoSink.onTexture]. */
    public data class IOSurface(
        val ioSurface: Long,
        override val width: Int,
        override val height: Int,
    ) : NativeVideoTexture

    /**
     * Linux: one plane of an RGB DMA-BUF ([fourcc] a DRM format, [modifier] its layout), written by
     * the GPU. [fd] stays the engine's and valid until the next texture or the session's release.
     */
    public data class DmaBuf(
        val fd: Int,
        override val width: Int,
        override val height: Int,
        val stride: Int,
        val fourcc: Int,
        val offset: Int,
        val modifier: Long,
    ) : NativeVideoTexture
}

/**
 * Where a desktop session's video goes: one per session, made by the factory passed to
 * [createDesktopPlaybackState]. Called from the engine's threads.
 */
@InternalMediaPlayerApi
public interface DesktopVideoSink {
    /**
     * The engine (re)allocated the texture it decodes into, or dropped it ([texture] null, on
     * release). Synchronous: a texture that must outlive the call is retained before returning.
     */
    public fun onTexture(texture: NativeVideoTexture?)

    /** A new frame was written into the current texture. */
    public fun onFrame()
}

private val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]+:")

/**
 * The form a desktop engine opens: URLs as they are, file paths and `file:` URIs (any of the
 * `file:/p`, `file://p`, `file:///p` shapes) as an absolute local path. A one-letter "scheme" is a
 * Windows drive letter, not a scheme.
 */
internal fun toEngineUri(uri: String): String {
    if (uri.startsWith("file:", ignoreCase = true)) {
        return runCatching { File(URI(uri.replace(" ", "%20"))).absolutePath }.getOrElse {
            val path = uri.removePrefix("file:").trimStart('/')
            File(if (File.separator == "/") "/$path" else path).absolutePath
        }
    }
    return if (SCHEME.containsMatchIn(uri)) uri else File(uri).absolutePath
}
