@file:OptIn(ExperimentalStdlibApi::class)
@file:Suppress("DEPRECATION")

package dev.nucleusframework.mediaplayer.smoothstreaming

import dev.nucleusframework.mediaplayer.web.WebStreaming

// Runs when the module loads: having media-smoothstreaming on the classpath is what enables Smooth
// Streaming, as with Media3's media3-exoplayer-smoothstreaming.
@kotlin.js.EagerInitialization
private val registration: Unit = WebStreaming.register(SmoothStreamingPlayer)
