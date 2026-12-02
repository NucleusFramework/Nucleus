@file:OptIn(ExperimentalStdlibApi::class)
@file:Suppress("DEPRECATION")

package dev.nucleusframework.mediaplayer.dash

import dev.nucleusframework.mediaplayer.web.WebStreaming

// Runs when the module loads: having media-dash on the classpath is what enables DASH, as with
// Media3's media3-exoplayer-dash.
@kotlin.js.EagerInitialization
private val registration: Unit = WebStreaming.register(DashJsPlayer)
