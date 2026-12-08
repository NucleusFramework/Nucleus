@file:OptIn(ExperimentalForeignApi::class)

package dev.nucleusframework.pdf.internal

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.interpretCPointer
import kotlinx.cinterop.toLong
import org.jetbrains.skia.Pixmap

internal actual fun pixelAddress(pixmap: Pixmap): Long = interpretCPointer<ByteVar>(pixmap.addr).toLong()
