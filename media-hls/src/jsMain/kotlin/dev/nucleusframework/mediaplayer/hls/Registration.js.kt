@file:OptIn(ExperimentalStdlibApi::class)
@file:Suppress("DEPRECATION")

package dev.nucleusframework.mediaplayer.hls

import dev.nucleusframework.mediaplayer.web.WebStreaming

// Runs when the module loads: having media-hls on the classpath is what enables HLS, as with
// Media3's media3-exoplayer-hls.
@kotlin.js.EagerInitialization
private val registration: Unit = WebStreaming.register(HlsJsPlayer)
