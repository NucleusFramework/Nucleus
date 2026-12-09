package dev.nucleusframework.pdf.internal

import androidx.compose.ui.graphics.ImageBitmap

/** The C symbol an `external fun` binds to: `@SymbolName` on Kotlin/Native, absent on the JVM. */
@OptIn(ExperimentalMultiplatform::class)
@OptionalExpectation
internal expect annotation class ExternalSymbolName(
    val name: String,
)

/**
 * Hands Kotlin arrays to C for one call: pinned on Kotlin/Native, copied into native memory on
 * JVM and Android. Arrays given to [output] hold what C wrote once the scope is [release]d.
 * Empty arrays map to a null pointer.
 */
internal expect class InteropScope() {
    /** A pointer C reads [bytes] from. */
    fun input(bytes: ByteArray): Long

    /** A pointer C writes UTF-16 units into, copied back into [array] on [release]. */
    fun output(array: CharArray): Long

    /** A pointer C writes `int32_t`s into, copied back into [array] on [release]. */
    fun output(array: IntArray): Long

    /** A pointer C writes `float`s into, copied back into [array] on [release]. */
    fun output(array: FloatArray): Long

    /** Copies every [output] back into its array and frees what the scope allocated. */
    fun release()
}

/** Runs [block] with a fresh [InteropScope], released (outputs copied back) when it returns. */
internal inline fun <R> interopScope(block: InteropScope.() -> R): R {
    val scope = InteropScope()
    try {
        return scope.block()
    } finally {
        scope.release()
    }
}

/** A NUL-terminated UTF-8 copy of [string] for a `const char*` parameter; null stays 0. */
internal fun InteropScope.cString(string: String?): Long =
    if (string ==
        null
    ) {
        0L
    } else {
        input(string.encodeToByteArray() + 0)
    }

/** Loads the NucleusPdf library (and PDFium beside it) once; a no-op where it is linked in. */
internal expect object PdfiumLibrary {
    fun ensureLoaded()
}

/**
 * Allocates a [width] × [height] bitmap, lets [render] write its pixels in place (pointer, row
 * stride in bytes, whether the memory is R,G,B,A rather than B,G,R,A) and returns it, or fails
 * when [render] returns false. No intermediate copy: PDFium draws into the bitmap's own memory.
 */
internal expect fun renderImageBitmap(
    width: Int,
    height: Int,
    render: (pixels: Long, stride: Int, rgba: Boolean) -> Boolean,
): ImageBitmap
