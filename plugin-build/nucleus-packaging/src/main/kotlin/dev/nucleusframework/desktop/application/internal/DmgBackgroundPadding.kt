/*
 * Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
 */

package dev.nucleusframework.desktop.application.internal

import dev.nucleusframework.packaging.NucleusLogger
import java.io.File
import javax.imageio.ImageIO

/**
 * Height of the macOS DMG window title bar in pixels.
 */
internal const val MACOS_DMG_TITLE_BAR_HEIGHT: Int = 28

/**
 * Copies a DMG background image (and any sibling `@2x` Retina variant) to [outputDir] without
 * re-encoding so multi-resolution TIFF metadata and PNG quality are preserved verbatim.
 */
internal fun padDmgBackgroundForTitleBar(
    source: File,
    outputDir: File,
    logger: NucleusLogger? = null,
): File {
    outputDir.mkdirs()
    val output = File(outputDir, source.name)
    source.copyTo(output, overwrite = true)
    logger?.info("Copied DMG background directly: ${source.name}")

    val retinaSource = File(source.parentFile, "${source.nameWithoutExtension}@2x.${source.extension}")
    if (retinaSource.isFile) {
        retinaSource.copyTo(File(outputDir, retinaSource.name), overwrite = true)
        logger?.info("Copied @2x Retina DMG background: ${retinaSource.name}")
    }

    return output
}

/**
 * Reads the dimensions of an image file.
 *
 * @return a [Pair] of `(width, height)` in pixels, or `null` if the image cannot be read.
 */
@Suppress("TooGenericExceptionCaught")
internal fun readImageDimensions(file: File): Pair<Int, Int>? =
    try {
        val readers = ImageIO.getImageReadersBySuffix(file.extension)
        if (!readers.hasNext()) {
            null
        } else {
            val reader = readers.next()
            ImageIO.createImageInputStream(file).use { stream ->
                reader.input = stream
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                reader.dispose()
                width to height
            }
        }
    } catch (_: Exception) {
        null
    }
