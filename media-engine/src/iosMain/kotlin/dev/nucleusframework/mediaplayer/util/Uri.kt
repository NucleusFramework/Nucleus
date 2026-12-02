package dev.nucleusframework.mediaplayer.util

import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.path

/** The file's `file://` URL. */
public actual fun PlatformFile.getUri(): String {
    val filePath = this.path.toString()
    return if (filePath.startsWith("file://")) {
        filePath
    } else {
        "file://$filePath"
    }
}
