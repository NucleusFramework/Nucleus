package dev.nucleusframework.mediaplayer.smoothstreaming

import dev.nucleusframework.mediaplayer.dash.attachDashJs
import dev.nucleusframework.mediaplayer.web.WebStream
import dev.nucleusframework.mediaplayer.web.WebStreamEvents
import dev.nucleusframework.mediaplayer.web.WebStreamingPlayer
import org.w3c.dom.HTMLVideoElement

/** Smooth Streaming (`<name>.ism/Manifest`) through dash.js and its MSS plugin, over MSE. */
internal object SmoothStreamingPlayer : WebStreamingPlayer {
    // Media3's own test: `.ism` or `.isml`, optionally followed by `/Manifest` (any case).
    private val manifest = Regex(""".*\.isml?(/manifest(\(.+\))?)?""", RegexOption.IGNORE_CASE)

    override fun handles(uri: String): Boolean = manifest.matches(uri.substringBefore('#').substringBefore('?'))

    override fun attach(
        video: HTMLVideoElement,
        uri: String,
        headers: Map<String, String>,
        events: WebStreamEvents,
    ): WebStream = attachDashJs(video, uri, headers, events, smoothStreaming = true)
}
