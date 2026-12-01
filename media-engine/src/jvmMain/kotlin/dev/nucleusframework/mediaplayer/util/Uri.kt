package dev.nucleusframework.mediaplayer.util

import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.path

/** The file's path. */
public actual fun PlatformFile.getUri(): String = this.path
