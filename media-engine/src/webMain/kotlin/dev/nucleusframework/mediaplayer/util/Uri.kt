package dev.nucleusframework.mediaplayer.util

import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.WebFile
import org.w3c.dom.url.URL

/** An object URL of the file's blob. */
public actual fun PlatformFile.getUri(): String =
    when (val file = webFile) {
        is WebFile.FileWrapper -> URL.createObjectURL(file.file)
        is WebFile.DirectoryWrapper -> error("Cannot open a directory as a media file.")
        else -> error("Unsupported web file: $file")
    }
