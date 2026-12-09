@file:Suppress("MagicNumber")

package dev.nucleusframework.pdfium

import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.DataView
import org.khronos.webgl.Int8Array

/**
 * pdfium.wasm on js: the emscripten module every generated function calls into. PDFium being
 * synchronous, it belongs in a Web Worker, never on a page's main thread (`pdf` runs it there).
 */
public object PdfiumWasm {
    private var installed: dynamic = null

    /**
     * Hands over the initialized emscripten module of bblanchon's `pdfium-wasm` build (the
     * `Module` its `pdfium.js` resolves, `onRuntimeInitialized` done), of the release this
     * module was generated from.
     */
    public fun install(module: dynamic) {
        installed = module
    }

    /** Whether [install] ran. */
    public val isInstalled: Boolean get() = installed != null

    internal val module: dynamic
        get() = installed ?: throw IllegalStateException("pdfium.wasm is not installed (PdfiumWasm.install)")
}

/** On js, PDFium is the module given to [PdfiumWasm.install]. */
public actual object PdfiumLibrary {
    /** Fails when [PdfiumWasm.install] has not run. */
    public actual fun ensureLoaded() {
        check(PdfiumWasm.isInstalled) { "pdfium.wasm is not installed (PdfiumWasm.install)" }
    }
}

/**
 * wasm32: pointers are 32-bit offsets into the module's linear memory. Views are made per call:
 * the memory's ArrayBuffer is replaced whenever it grows.
 */
@Suppress("TooManyFunctions")
public actual object PdfiumMemory {
    public actual val pointerSize: Int = 4

    private fun heap(): ArrayBuffer =
        PdfiumWasm.module.HEAPU8.buffer
            .unsafeCast<ArrayBuffer>()

    private fun view(): DataView = DataView(heap())

    /** Allocates [size] zeroed bytes; 0 when [size] is not positive. */
    public actual fun alloc(size: Int): Long =
        if (size <=
            0
        ) {
            0L
        } else {
            (PdfiumWasm.module._calloc(1, size) as Int).toLong()
        }

    /** Frees what [alloc] returned; 0 is ignored. */
    public actual fun free(pointer: Long) {
        if (pointer != 0L) PdfiumWasm.module._free(pointer.toInt())
    }

    /** Copies [length] bytes at [pointer] into [destination] from [offset]. */
    public actual fun read(
        pointer: Long,
        destination: ByteArray,
        offset: Int,
        length: Int,
    ) {
        require(offset >= 0 && length >= 0 && offset + length <= destination.size) { "Out of the array's bounds" }
        if (length > 0) destination.unsafeCast<Int8Array>().set(Int8Array(heap(), pointer.toInt(), length), offset)
    }

    /** Copies [length] bytes of [source] from [offset] to [pointer]. */
    public actual fun write(
        pointer: Long,
        source: ByteArray,
        offset: Int,
        length: Int,
    ) {
        require(offset >= 0 && length >= 0 && offset + length <= source.size) { "Out of the array's bounds" }
        if (length > 0) {
            Int8Array(heap(), pointer.toInt(), length).set(
                source.unsafeCast<Int8Array>().subarray(
                    offset,
                    offset + length,
                ),
            )
        }
    }

    /** Sets [length] bytes at [pointer] to [value]. */
    public actual fun fill(
        pointer: Long,
        value: Int,
        length: Int,
    ) {
        if (length > 0) PdfiumWasm.module.HEAPU8.fill(value, pointer.toInt(), pointer.toInt() + length)
    }

    /** The 32-bit int at [pointer]. */
    public actual fun getInt(pointer: Long): Int = view().getInt32(pointer.toInt(), true)

    /** Writes the 32-bit [value] at [pointer]. */
    public actual fun setInt(
        pointer: Long,
        value: Int,
    ): Unit = view().setInt32(pointer.toInt(), value, true)

    /** The float at [pointer]. */
    public actual fun getFloat(pointer: Long): Float = view().getFloat32(pointer.toInt(), true)

    /** The double at [pointer]. */
    public actual fun getDouble(pointer: Long): Double = view().getFloat64(pointer.toInt(), true)

    /** The pointer stored at [pointer]. */
    public actual fun getPointer(pointer: Long): Long = view().getInt32(pointer.toInt(), true).toLong()
}
