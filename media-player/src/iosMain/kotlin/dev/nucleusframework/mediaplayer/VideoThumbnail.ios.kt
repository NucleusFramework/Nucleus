package dev.nucleusframework.mediaplayer

import androidx.compose.ui.graphics.ImageBitmap

// Not written yet on iOS (AVAssetImageGenerator would decode it).

/** Decodes the frame of [uri] containing [positionMs]: see the common declaration. */
public actual suspend fun loadVideoThumbnail(
    uri: String,
    positionMs: Long,
    maxSize: Int,
    headers: Map<String, String>,
): ImageBitmap? = null
