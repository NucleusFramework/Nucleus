@file:JvmName("PdfiumJni")

package dev.nucleusframework.pdf.internal

import java.nio.ByteBuffer
import java.nio.ByteOrder

// JVM + Android: the arrays are copied into memory from NucleusPdf_alloc, through a direct
// buffer over it, and copied back on release.

/** A direct buffer over [size] bytes at [ptr] (nucleus_pdf_jni.c). */
private external fun directBuffer(
    ptr: Long,
    size: Int,
): ByteBuffer

private fun bufferAt(
    ptr: Long,
    size: Int,
): ByteBuffer = directBuffer(ptr, size).order(ByteOrder.nativeOrder())

internal actual class InteropScope actual constructor() {
    private val allocations = ArrayList<Long>(2)
    private val copyBacks = ArrayList<() -> Unit>(2)

    private fun allocate(bytes: Int): Long {
        if (bytes == 0) return 0L
        val ptr = pdfiumAlloc(bytes)
        check(ptr != 0L) { "Out of native memory ($bytes bytes)" }
        allocations += ptr
        return ptr
    }

    actual fun input(bytes: ByteArray): Long =
        allocate(bytes.size).also {
            if (it !=
                0L
            ) {
                bufferAt(it, bytes.size).put(bytes)
            }
        }

    actual fun output(array: CharArray): Long =
        allocate(array.size * Char.SIZE_BYTES).also { ptr ->
            if (ptr != 0L) copyBacks += { bufferAt(ptr, array.size * Char.SIZE_BYTES).asCharBuffer().get(array) }
        }

    actual fun output(array: IntArray): Long =
        allocate(array.size * Int.SIZE_BYTES).also { ptr ->
            if (ptr != 0L) copyBacks += { bufferAt(ptr, array.size * Int.SIZE_BYTES).asIntBuffer().get(array) }
        }

    actual fun output(array: FloatArray): Long =
        allocate(array.size * Float.SIZE_BYTES).also { ptr ->
            if (ptr != 0L) copyBacks += { bufferAt(ptr, array.size * Float.SIZE_BYTES).asFloatBuffer().get(array) }
        }

    actual fun release() {
        try {
            copyBacks.forEach { it() }
        } finally {
            copyBacks.clear()
            allocations.forEach(::pdfiumFree)
            allocations.clear()
        }
    }
}
