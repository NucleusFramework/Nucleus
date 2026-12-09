@file:OptIn(ExperimentalForeignApi::class)

package dev.nucleusframework.pdf.internal

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.Pinned
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.pin
import kotlinx.cinterop.toLong

// Kotlin/Native: the externals call the C symbols directly; arrays are pinned, never copied.

internal actual typealias ExternalSymbolName = kotlin.native.SymbolName

internal actual class InteropScope actual constructor() {
    private val pinned = ArrayList<Pinned<*>>(2)

    private fun <T : Any> keep(pin: Pinned<T>): Pinned<T> = pin.also { pinned += it }

    actual fun input(bytes: ByteArray): Long = if (bytes.isEmpty()) 0L else keep(bytes.pin()).addressOf(0).toLong()

    actual fun output(array: CharArray): Long = if (array.isEmpty()) 0L else keep(array.pin()).addressOf(0).toLong()

    actual fun output(array: IntArray): Long = if (array.isEmpty()) 0L else keep(array.pin()).addressOf(0).toLong()

    actual fun output(array: FloatArray): Long = if (array.isEmpty()) 0L else keep(array.pin()).addressOf(0).toLong()

    // C wrote straight into the pinned arrays.
    actual fun release() {
        pinned.forEach { it.unpin() }
        pinned.clear()
    }
}

/** The NucleusPdf and PDFium static libraries are linked into the binary (pdfium cinterop). */
internal actual object PdfiumLibrary {
    actual fun ensureLoaded() = Unit
}
