@file:OptIn(ExperimentalAtomicApi::class)

package dev.nucleusframework.pdfium

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The registry behind every generated callback struct (`FPDF_FORMFILLINFO.create(handler)`,
 * `FPDF_FILEWRITE.create(...)`, ...): PDFium calls a native trampoline, which finds the Kotlin
 * handler by the struct's address. On JVM and Android the trampolines are C functions that
 * upcall through JNI, on iOS `staticCFunction`s, on js functions added to pdfium.wasm's table.
 */
public object PdfiumCallbacks {
    private val handlers = AtomicReference<Map<Long, Any>>(emptyMap())
    private val addresses = LongArray(PDFIUM_CALLBACK_COUNT)

    /**
     * Receives what a callback lambda threw: an exception cannot unwind through PDFium's C
     * frames, so it is caught, handed here and the callback returns 0. Ignored by default.
     */
    public var onError: (Throwable) -> Unit = {}

    /** The number of structs whose handler is registered (made by `create`, not released). */
    public val registeredCount: Int get() = handlers.load().size

    internal fun register(
        pointer: Long,
        handler: Any,
    ) {
        while (true) {
            val current = handlers.load()
            if (handlers.compareAndSet(current, current + (pointer to handler))) return
        }
    }

    internal fun unregister(pointer: Long) {
        while (true) {
            val current = handlers.load()
            if (handlers.compareAndSet(current, current - pointer)) return
        }
    }

    internal fun handler(pointer: Long): Any? = handlers.load()[pointer]

    /** The trampoline of callback signature [index], made once (a benign race makes it twice). */
    internal fun address(index: Int): Long {
        val known = addresses[index]
        if (known != 0L) return known
        return pdfiumCallbackAddress(index).also { addresses[index] = it }
    }

    @Suppress("TooGenericExceptionCaught")
    internal inline fun <R> guard(
        fallback: R,
        block: () -> R,
    ): R =
        try {
            block()
        } catch (e: Throwable) {
            runCatching { onError(e) }
            fallback
        }
}

/** The kinds of struct fields the generated layouts are made of. */
public enum class PdfiumFieldKind {
    /** `int8_t`, `char`. */
    I8,

    /** `int16_t`, `unsigned short`. */
    I16,

    /** `int32_t`, `int`, enums. */
    I32,

    /** `int64_t`. */
    I64,

    /** `float`. */
    F32,

    /** `double`. */
    F64,

    /** Any pointer, function pointers included. */
    PTR,

    /** `long` / `unsigned long` (4 bytes on Windows and wasm). */
    CLONG,

    /** `size_t`. */
    SIZE,
}

/**
 * A C struct's layout under the platform's ABI (natural alignment, the struct padded to its
 * widest member): the generated struct classes compute theirs once.
 */
public class PdfiumStructLayout(
    vararg kinds: PdfiumFieldKind,
) {
    private val offsets = IntArray(kinds.size)

    /** `sizeof` of the struct. */
    public val size: Int

    init {
        var offset = 0
        var alignment = 1
        kinds.forEachIndexed { i, kind ->
            val width = width(kind)
            alignment = maxOf(alignment, width)
            offset = (offset + width - 1) / width * width
            offsets[i] = offset
            offset += width
        }
        size = (offset + alignment - 1) / alignment * alignment
    }

    /** `offsetof` the [index]th field. */
    public fun offset(index: Int): Int = offsets[index]

    /** Field widths, from [PdfiumMemory]. */
    public companion object {
        private fun width(kind: PdfiumFieldKind): Int =
            when (kind) {
                PdfiumFieldKind.I8 -> Byte.SIZE_BYTES
                PdfiumFieldKind.I16 -> Short.SIZE_BYTES
                PdfiumFieldKind.I32, PdfiumFieldKind.F32 -> Int.SIZE_BYTES
                PdfiumFieldKind.I64, PdfiumFieldKind.F64 -> Long.SIZE_BYTES
                PdfiumFieldKind.PTR, PdfiumFieldKind.SIZE -> PdfiumMemory.pointerSize
                PdfiumFieldKind.CLONG -> PdfiumMemory.cLongSize
            }

        /** Allocates [size] zeroed bytes; throws when out of memory. */
        public fun allocate(size: Int): Long =
            PdfiumMemory.alloc(size).also { check(it != 0L) { "Out of native memory" } }
    }
}
