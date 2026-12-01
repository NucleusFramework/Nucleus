package dev.nucleusframework.mediaplayer.util

import io.github.vinceglb.filekit.AndroidFile
import io.github.vinceglb.filekit.PlatformFile

/** The file's content URI, or its path for a plain file. */
public actual fun PlatformFile.getUri(): String =
    when (val androidFile = this.androidFile) {
        is AndroidFile.UriWrapper -> androidFile.uri.toString()
        is AndroidFile.FileWrapper -> androidFile.file.path
    }
