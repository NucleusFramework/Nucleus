package dev.nucleusframework.mediaplayer.util

import io.github.vinceglb.filekit.PlatformFile

/**
 * The URI a player opens for this file: a path on the desktop, a `file://` URL on iOS, a content
 * URI on Android, an object URL on the web.
 */
public expect fun PlatformFile.getUri(): String
