package dev.nucleusframework.mediaplayer.smoothstreaming

// AVFoundation has no Smooth Streaming, so iOS plays none of it.
// The iOS targets carry nothing, but they still need one source file: without it Kotlin/Native
// produces no klib and the iOS publications of this module fail on the missing file.
internal object SmoothStreamingIos
