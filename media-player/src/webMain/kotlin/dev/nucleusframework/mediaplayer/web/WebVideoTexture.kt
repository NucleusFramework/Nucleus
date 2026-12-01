@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.nucleusframework.mediaplayer.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import dev.nucleusframework.mediaplayer.VideoPlayerState
import org.khronos.webgl.WebGLRenderingContext
import org.khronos.webgl.WebGLTexture
import org.w3c.dom.HTMLVideoElement
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.js

/**
 * Copies the frame [video] shows now into [texture] (bound to the render target's framebuffer,
 * the video's size), flipped to the framebuffer's bottom-up rows. A GPU copy: the browser's
 * decoder output never reaches the CPU.
 */
@Suppress("UnusedParameter") // read by the JavaScript body
internal fun uploadVideoFrame(
    gl: WebGLRenderingContext,
    texture: WebGLTexture,
    video: HTMLVideoElement,
): Unit =
    js(
        """(function () {
            if (video.readyState < 2 || video.videoWidth === 0) return;
            gl.bindTexture(gl.TEXTURE_2D, texture);
            gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL, true);
            gl.texSubImage2D(gl.TEXTURE_2D, 0, 0, 0, gl.RGBA, gl.UNSIGNED_BYTE, video);
            gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL, false);
            gl.bindTexture(gl.TEXTURE_2D, null);
        })()""",
    )

/** Clears the bound framebuffer (the render target's texture) to transparent. */
@Suppress("UnusedParameter") // read by the JavaScript body
internal fun clearTexture(gl: WebGLRenderingContext): Unit =
    js(
        """(function () {
            gl.disable(gl.SCISSOR_TEST);
            gl.clearColor(0, 0, 0, 0);
            gl.clear(gl.COLOR_BUFFER_BIT);
        })()""",
    )

/**
 * Calls [onEvent] whenever [video] may show another frame: loaded, seeked, resized, playing.
 * Returns the function that stops listening.
 */
internal fun watchVideoEvents(
    video: HTMLVideoElement,
    onEvent: () -> Unit,
): () -> Unit {
    val handle = addVideoListeners(video, onEvent)
    return { removeVideoListeners(video, handle) }
}

@Suppress("UnusedParameter") // read by the JavaScript body
private fun addVideoListeners(
    video: HTMLVideoElement,
    onEvent: () -> Unit,
): JsAny =
    js(
        """(function () {
            var listener = function () { onEvent(); };
            ['loadeddata', 'seeked', 'resize', 'play', 'playing', 'canplay'].forEach(function (type) {
                video.addEventListener(type, listener);
            });
            return listener;
        })()""",
    )

@Suppress("UnusedParameter") // read by the JavaScript body
private fun removeVideoListeners(
    video: HTMLVideoElement,
    listener: JsAny,
): Unit =
    js(
        """['loadeddata', 'seeked', 'resize', 'play', 'playing', 'canplay'].forEach(function (type) {
            video.removeEventListener(type, listener);
        })""",
    )

/**
 * Puts the page in the browser's fullscreen while [playerState] is fullscreen, and leaves it when
 * the state does; the user leaving it (Esc, the browser's own UI) turns the state off. Only a
 * fullscreen this player entered is left: an app already fullscreen stays so.
 */
@Composable
internal fun BrowserFullscreen(playerState: VideoPlayerState) {
    val entered = remember(playerState) { BooleanArray(1) }
    val fullscreen = playerState.isFullscreen
    LaunchedEffect(playerState, fullscreen) {
        if (fullscreen && !isPageFullscreen()) {
            entered[0] = true
            requestPageFullscreen()
        } else if (!fullscreen && entered[0]) {
            entered[0] = false
            if (isPageFullscreen()) exitPageFullscreen()
        }
    }
    DisposableEffect(playerState) {
        val listener =
            addFullscreenListener {
                if (!isPageFullscreen() && entered[0]) {
                    entered[0] = false
                    playerState.isFullscreen = false
                }
            }
        onDispose {
            removeFullscreenListener(listener)
            if (entered[0] && isPageFullscreen()) exitPageFullscreen()
        }
    }
}

private fun isPageFullscreen(): Boolean = js("document.fullscreenElement != null")

// Rejected without a user gesture: the in-page fullscreen layout still fills the window.
private fun requestPageFullscreen(): Unit = js("document.documentElement.requestFullscreen().catch(function () {})")

private fun exitPageFullscreen(): Unit = js("document.exitFullscreen().catch(function () {})")

@Suppress("UnusedParameter") // read by the JavaScript body
private fun addFullscreenListener(onChange: () -> Unit): JsAny =
    js(
        """(function () {
            var listener = function () { onChange(); };
            document.addEventListener('fullscreenchange', listener);
            return listener;
        })()""",
    )

@Suppress("UnusedParameter") // read by the JavaScript body
private fun removeFullscreenListener(
    listener: JsAny,
): Unit = js("document.removeEventListener('fullscreenchange', listener)")
