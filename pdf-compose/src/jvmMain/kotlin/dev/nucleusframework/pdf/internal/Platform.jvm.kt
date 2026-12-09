package dev.nucleusframework.pdf.internal

import org.jetbrains.skia.Pixmap

internal actual fun pixelAddress(pixmap: Pixmap): Long = pixmap.addr
