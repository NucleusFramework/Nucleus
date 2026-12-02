package dev.nucleusframework.mediaplayer

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.nucleusframework.mediaplayer.desktop.DesktopVideoSink
import dev.nucleusframework.mediaplayer.desktop.NativeVideoTexture
import dev.nucleusframework.mediaplayer.desktop.createDesktopPlaybackState
import dev.nucleusframework.window.tao.TextureViewController
import dev.nucleusframework.window.tao.TextureViewSource
import dev.nucleusframework.window.tao.nucleusD3D11SharedTextureSource
import dev.nucleusframework.window.tao.nucleusDmaBufTextureSource
import dev.nucleusframework.window.tao.nucleusIOSurfaceTextureSource

/** Creates the desktop player: Media Foundation on Windows, AVFoundation on macOS, GStreamer on Linux. */
public actual fun createVideoPlayerState(
    audioMode: AudioMode,
    cacheConfig: CacheConfig,
): VideoPlayerState = DefaultVideoPlayerState(createDesktopPlaybackState(::TextureViewSink))

/**
 * A desktop session's video as window-runtime's `TextureView` composites it, with no CPU copy.
 * [source] changes when the engine reallocates its texture (a new video size); [controller] is
 * signalled once per decoded frame, from the engine's thread.
 */
internal class TextureViewSink : DesktopVideoSink {
    var source: TextureViewSource? by mutableStateOf(null)
    val controller: TextureViewController = TextureViewController()

    // Synchronous: the IOSurface source retains the surface before the engine may drop it.
    override fun onTexture(texture: NativeVideoTexture?) {
        source =
            when (texture) {
                null -> null
                is NativeVideoTexture.D3D11Shared ->
                    nucleusD3D11SharedTextureSource(texture.sharedHandle, texture.width, texture.height)
                is NativeVideoTexture.IOSurface ->
                    nucleusIOSurfaceTextureSource(texture.ioSurface, texture.width, texture.height)
                is NativeVideoTexture.DmaBuf ->
                    nucleusDmaBufTextureSource(
                        texture.fd,
                        texture.width,
                        texture.height,
                        texture.stride,
                        texture.fourcc,
                        texture.offset,
                        texture.modifier,
                    )
            }
    }

    override fun onFrame() = controller.markFrameAvailable()
}
