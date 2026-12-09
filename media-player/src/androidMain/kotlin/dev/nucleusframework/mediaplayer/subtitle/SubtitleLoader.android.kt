package dev.nucleusframework.mediaplayer.subtitle

import android.net.Uri
import com.kdroid.androidcontextprovider.ContextProvider
import dev.nucleusframework.mediaplayer.util.TaggedLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

private val androidSubtitleLogger = TaggedLogger("AndroidSubtitleLoader")

/**
 * Reads a subtitle file from an HTTP(S) URL, a `content:` or `file:` URI or a path; empty when
 * it fails.
 */
internal actual suspend fun loadSubtitleBytes(src: String): ByteArray =
    withContext(Dispatchers.IO) {
        try {
            when {
                src.startsWith("http://") || src.startsWith("https://") -> {
                    val connection = URL(src).openConnection() as HttpURLConnection
                    connection.connectTimeout = TIMEOUT_MS
                    connection.readTimeout = TIMEOUT_MS
                    try {
                        connection.inputStream.use { it.readBytes() }
                    } finally {
                        connection.disconnect()
                    }
                }
                src.startsWith("content://") || src.startsWith("file://") -> {
                    val resolver = ContextProvider.getContext().contentResolver
                    resolver.openInputStream(Uri.parse(src))?.use { it.readBytes() } ?: ByteArray(0)
                }
                else -> File(src).readBytes()
            }
        } catch (e: Exception) {
            androidSubtitleLogger.e { "Failed to load subtitle file $src: ${e.message}" }
            ByteArray(0)
        }
    }

private const val TIMEOUT_MS = 10_000
