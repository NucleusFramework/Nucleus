package dev.nucleusframework.mediaplayer.subtitle

import dev.nucleusframework.mediaplayer.util.TaggedLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URI

private val jvmSubtitleLogger = TaggedLogger("JvmSubtitleLoader")

/** Reads a subtitle file from an HTTP(S) URL, a `file:` URI or a path; empty when it fails. */
internal actual suspend fun loadSubtitleBytes(src: String): ByteArray =
    withContext(Dispatchers.IO) {
        try {
            when {
                src.startsWith("http://") || src.startsWith("https://") -> {
                    val connection = URI(src).toURL().openConnection() as HttpURLConnection
                    connection.connectTimeout = TIMEOUT_MS
                    connection.readTimeout = TIMEOUT_MS
                    try {
                        connection.inputStream.use { it.readBytes() }
                    } finally {
                        connection.disconnect()
                    }
                }
                src.startsWith("file:") -> File(URI(src)).readBytes()
                else -> File(src).readBytes()
            }
        } catch (e: Exception) {
            jvmSubtitleLogger.e { "Failed to load subtitle file $src: ${e.message}" }
            ByteArray(0)
        }
    }

private const val TIMEOUT_MS = 10_000
