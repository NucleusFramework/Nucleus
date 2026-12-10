package dev.nucleusframework.mediaplayer.subtitle

import dev.nucleusframework.mediaplayer.util.TaggedLogger
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.Foundation.NSData
import platform.Foundation.NSURL
import platform.Foundation.dataWithContentsOfURL
import platform.posix.memcpy

private val iosSubtitleLogger = TaggedLogger("IosSubtitleLoader")

/** Reads a subtitle file from an HTTP(S) URL, a `file:` URI or a path; empty when it fails. */
@OptIn(ExperimentalForeignApi::class)
internal actual suspend fun loadSubtitleBytes(src: String): ByteArray =
    withContext(Dispatchers.Default) {
        val url =
            when {
                src.startsWith(
                    "http://",
                ) ||
                    src.startsWith("https://") ||
                    src.startsWith("file:") -> NSURL(string = src)
                else -> NSURL.fileURLWithPath(src)
            }
        val data = NSData.dataWithContentsOfURL(url)
        if (data == null) {
            iosSubtitleLogger.e { "Failed to load subtitle file $src" }
            return@withContext ByteArray(0)
        }
        val bytes = ByteArray(data.length.toInt())
        if (bytes.isNotEmpty()) bytes.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) }
        bytes
    }
