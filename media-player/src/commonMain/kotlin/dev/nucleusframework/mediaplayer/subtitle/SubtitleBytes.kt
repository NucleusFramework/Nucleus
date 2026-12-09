// Byte-level decoding: masks, shifts and byte order marks.
@file:Suppress("MagicNumber")

package dev.nucleusframework.mediaplayer.subtitle

/**
 * Decodes subtitle text: UTF-8 unless a byte order mark says UTF-16 (common for ASS files
 * written on Windows); a UTF-8 mark is dropped.
 */
internal fun decodeSubtitleText(bytes: ByteArray): String {
    if (bytes.size >= 2) {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        if (b0 == 0xFF && b1 == 0xFE) return decodeUtf16(bytes, 2, littleEndian = true)
        if (b0 == 0xFE && b1 == 0xFF) return decodeUtf16(bytes, 2, littleEndian = false)
    }
    val text = bytes.decodeToString()
    return if (text.startsWith('﻿')) text.substring(1) else text
}

private fun decodeUtf16(
    bytes: ByteArray,
    offset: Int,
    littleEndian: Boolean,
): String {
    val chars = CharArray((bytes.size - offset) / 2)
    for (i in chars.indices) {
        val a = bytes[offset + 2 * i].toInt() and 0xFF
        val b = bytes[offset + 2 * i + 1].toInt() and 0xFF
        chars[i] = (if (littleEndian) (b shl 8) or a else (a shl 8) or b).toChar()
    }
    return chars.concatToString()
}

/** The ARGB pixels as BGRA bytes, the N32 layout of Skia on little-endian machines. */
internal fun SubtitleBitmap.toBgraBytes(): ByteArray {
    val bytes = ByteArray(pixels.size * 4)
    for (i in pixels.indices) {
        val p = pixels[i]
        bytes[4 * i] = p.toByte()
        bytes[4 * i + 1] = (p shr 8).toByte()
        bytes[4 * i + 2] = (p shr 16).toByte()
        bytes[4 * i + 3] = (p shr 24).toByte()
    }
    return bytes
}
