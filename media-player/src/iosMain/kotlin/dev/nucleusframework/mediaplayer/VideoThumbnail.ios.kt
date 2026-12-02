@file:OptIn(ExperimentalForeignApi::class)

package dev.nucleusframework.mediaplayer

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import platform.AVFoundation.AVAssetImageGenerator
import platform.AVFoundation.AVAssetImageGeneratorSucceeded
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.AVURLAssetPreferPreciseDurationAndTimingKey
import platform.AVFoundation.valueWithCMTime
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGContextSetInterpolationQuality
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.CGImageRelease
import platform.CoreGraphics.CGImageRetain
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.kCGBitmapByteOrder32Little
import platform.CoreGraphics.kCGInterpolationDefault
import platform.CoreMedia.CMTimeMake
import platform.Foundation.NSURL
import platform.Foundation.NSValue
import kotlin.coroutines.resume

/** Decodes the frame of [uri] containing [positionMs]: see the common declaration. */
@Suppress("MagicNumber") // milliseconds and the 4 bytes, 8 bits of a BGRA pixel
public actual suspend fun loadVideoThumbnail(
    uri: String,
    positionMs: Long,
    maxSize: Int,
    headers: Map<String, String>,
): ImageBitmap? {
    val url =
        when {
            uri.startsWith("/") -> NSURL.fileURLWithPath(uri)
            else -> NSURL.URLWithString(uri)
        } ?: return null
    val options =
        buildMap<Any?, Any?> {
            put(AVURLAssetPreferPreciseDurationAndTimingKey, true)
            // AVURLAssetHTTPHeaderFieldsKey: the request headers of every request of the asset.
            if (headers.isNotEmpty()) put("AVURLAssetHTTPHeaderFieldsKey", headers)
        }
    val generator =
        AVAssetImageGenerator(AVURLAsset.URLAssetWithURL(url, options)).apply {
            appliesPreferredTrackTransform = true
            // The frame containing the time, not the nearest key frame.
            requestedTimeToleranceBefore = CMTimeMake(0, 1)
            requestedTimeToleranceAfter = CMTimeMake(0, 1)
        }
    val image =
        suspendCancellableCoroutine<CGImageRef?> { cont ->
            generator.generateCGImagesAsynchronouslyForTimes(
                listOf(NSValue.valueWithCMTime(CMTimeMake(positionMs.coerceAtLeast(0), 1000))),
            ) { _, cg, _, result, _ ->
                cont.resume(if (result == AVAssetImageGeneratorSucceeded && cg != null) CGImageRetain(cg) else null)
            }
            cont.invokeOnCancellation { generator.cancelAllCGImageGeneration() }
        } ?: return null
    try {
        val (w, h) = fitThumbnail(CGImageGetWidth(image).toInt(), CGImageGetHeight(image).toInt(), maxSize)
        // BGRA bytes, opaque: what Skia reads as BGRA_8888.
        val pixels = ByteArray(w * h * 4)
        val space = CGColorSpaceCreateDeviceRGB()
        pixels.usePinned { pinned ->
            val context =
                CGBitmapContextCreate(
                    pinned.addressOf(0),
                    w.toULong(),
                    h.toULong(),
                    8u,
                    (w * 4).toULong(),
                    space,
                    CGImageAlphaInfo.kCGImageAlphaNoneSkipFirst.value or kCGBitmapByteOrder32Little,
                )
            CGContextSetInterpolationQuality(context, kCGInterpolationDefault)
            CGContextDrawImage(context, CGRectMake(0.0, 0.0, w.toDouble(), h.toDouble()), image)
            CGContextRelease(context)
        }
        CGColorSpaceRelease(space)
        return Image
            .makeRaster(ImageInfo(w, h, ColorType.BGRA_8888, ColorAlphaType.OPAQUE), pixels, w * 4)
            .toComposeImageBitmap()
    } finally {
        CGImageRelease(image)
    }
}
