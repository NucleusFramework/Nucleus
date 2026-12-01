package dev.nucleusframework.mediaplayer

import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.kdroid.androidcontextprovider.ContextProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.floor

/** Decodes the frame of [uri] containing [positionMs]: see the common declaration. */
public actual suspend fun loadVideoThumbnail(
    uri: String,
    positionMs: Long,
    maxSize: Int,
    headers: Map<String, String>,
): ImageBitmap? =
    withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            when {
                uri.startsWith("http://") || uri.startsWith("https://") -> retriever.setDataSource(uri, headers)
                uri.startsWith("/") -> retriever.setDataSource(uri)
                uri.startsWith("file://") -> retriever.setDataSource(Uri.parse(uri).path)
                else -> retriever.setDataSource(ContextProvider.getContext(), Uri.parse(uri))
            }
            val timeUs = frameMiddleUs(uri, headers, positionMs.coerceAtLeast(0))
            val frame =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST, maxSize, maxSize)
                } else {
                    retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)?.let { full ->
                        val (w, h) = fitThumbnail(full.width, full.height, maxSize)
                        if (w == full.width && h == full.height) full else Bitmap.createScaledBitmap(full, w, h, true)
                    }
                }
            frame?.asImageBitmap()
        } catch (
            @Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception,
        ) {
            null // unreadable media: no thumbnail, as documented
        } finally {
            retriever.release()
        }
    }

/**
 * OPTION_CLOSEST takes the frame nearest a time, the contract the frame containing it: aimed at
 * the middle of that frame, the nearest is the one containing [positionMs]. The frame rate is the
 * video track's (`MediaExtractor`: the container's duration includes the audio, so frame count ÷
 * duration drifts); without one, [positionMs] itself.
 */
private fun frameMiddleUs(
    uri: String,
    headers: Map<String, String>,
    positionMs: Long,
): Long {
    val fps = videoFrameRate(uri, headers) ?: return positionMs * US_PER_MS
    val frame = floor(positionMs * fps / MS_PER_S + FRAME_EPSILON)
    return ((frame + HALF) / fps * US_PER_S).toLong()
}

private fun videoFrameRate(
    uri: String,
    headers: Map<String, String>,
): Double? {
    val extractor = MediaExtractor()
    return try {
        when {
            uri.startsWith("http://") || uri.startsWith("https://") -> extractor.setDataSource(uri, headers)
            uri.startsWith("/") -> extractor.setDataSource(uri)
            uri.startsWith("file://") -> extractor.setDataSource(Uri.parse(uri).path!!)
            else -> extractor.setDataSource(ContextProvider.getContext(), Uri.parse(uri), headers)
        }
        (0 until extractor.trackCount)
            .map { extractor.getTrackFormat(it) }
            .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            ?.takeIf { it.containsKey(MediaFormat.KEY_FRAME_RATE) }
            ?.let { format ->
                runCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble() }
                    .getOrElse { format.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble() }
            }?.takeIf { it > 0 }
    } catch (
        @Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception,
    ) {
        null // no frame rate: the target itself is aimed at
    } finally {
        extractor.release()
    }
}

private const val US_PER_MS = 1_000L
private const val MS_PER_S = 1_000.0
private const val US_PER_S = 1_000_000.0
private const val FRAME_EPSILON = 1e-6
private const val HALF = 0.5
