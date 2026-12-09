@file:Suppress("MagicNumber")

package dev.nucleusframework.pdfium

import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.DataView
import org.khronos.webgl.Int8Array
import kotlin.js.Promise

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

    /**
     * Loads pdfium.wasm into this context (the page, or a worker of the app's own) and
     * [install]s it: imports [runtimeUrl], the ES module `pdf` ships beside `pdfium.wasm`
     * (`pdfium_runtime.mjs`, served from the bundle root), and resolves once the runtime is up.
     * PDFium is synchronous: on a page's main thread every call blocks painting, so keep raw work
     * small there, or load it in a worker. This instance is not the one `pdf`'s `PdfDocument`s
     * live in (their worker's): handles do not cross between the two.
     */
    public fun load(runtimeUrl: String = "pdfium_runtime.mjs"): Promise<Unit> {
        if (isInstalled) return Promise.resolve(Unit)
        // A dynamic import the bundler cannot see: the runtime is a file served beside the app.
        // Resolved against the page (or worker) URL, like the files of the app beside it.
        val importModule: (String) -> Promise<dynamic> =
            js(
                "new Function('u', 'return import(new URL(u, " +
                    "(self.document && self.document.baseURI) || self.location.href).href)')",
            )
        val config: dynamic =
            js("({ locateFile: function (p) { return p; }, print: function () {}, printErr: function () {} })")
        return importModule(runtimeUrl)
            .then { runtime: dynamic ->
                runtime.initPdfium(config).unsafeCast<Promise<dynamic>>()
            }.then { module: dynamic ->
                install(module)
            }
    }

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
 * wasm32: pointers are 32-bit offsets into the module's linear memory. The memory's ArrayBuffer
 * is replaced whenever it grows: the DataView over it is made again only then (one per call was
 * an allocation per field read, several per character in a text layout).
 */
@Suppress("TooManyFunctions") // One accessor per C type: a table, not a design smell.
public actual object PdfiumMemory {
    public actual val pointerSize: Int = 4

    private var viewBuffer: ArrayBuffer? = null
    private var cachedView: DataView? = null

    private fun heap(): ArrayBuffer =
        PdfiumWasm.module.HEAPU8.buffer
            .unsafeCast<ArrayBuffer>()

    private fun view(): DataView {
        val buffer = heap()
        cachedView?.let { if (viewBuffer === buffer) return it }
        return DataView(buffer).also {
            viewBuffer = buffer
            cachedView = it
        }
    }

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

    /** `unsigned long` is 32-bit on wasm32. */
    public actual val cLongSize: Int = 4

    /** The `int8_t` at [pointer]. */
    public actual fun getByte(pointer: Long): Byte = view().getInt8(pointer.toInt())

    /** Writes the `int8_t` [value] at [pointer]. */
    public actual fun setByte(
        pointer: Long,
        value: Byte,
    ): Unit = view().setInt8(pointer.toInt(), value)

    /** The `int16_t` at [pointer]. */
    public actual fun getShort(pointer: Long): Short = view().getInt16(pointer.toInt(), true)

    /** Writes the `int16_t` [value] at [pointer]. */
    public actual fun setShort(
        pointer: Long,
        value: Short,
    ): Unit = view().setInt16(pointer.toInt(), value, true)

    /** The `int64_t` at [pointer], from its two little-endian halves. */
    public actual fun getLong(pointer: Long): Long {
        val low = view().getInt32(pointer.toInt(), true).toLong() and 0xFFFFFFFFL
        val high = view().getInt32(pointer.toInt() + 4, true).toLong()
        return (high shl 32) or low
    }

    /** Writes the `int64_t` [value] at [pointer], as two little-endian halves. */
    public actual fun setLong(
        pointer: Long,
        value: Long,
    ) {
        view().setInt32(pointer.toInt(), value.toInt(), true)
        view().setInt32(pointer.toInt() + 4, (value ushr 32).toInt(), true)
    }

    /** Writes the `float` [value] at [pointer]. */
    public actual fun setFloat(
        pointer: Long,
        value: Float,
    ): Unit = view().setFloat32(pointer.toInt(), value, true)

    /** Writes the `double` [value] at [pointer]. */
    public actual fun setDouble(
        pointer: Long,
        value: Double,
    ): Unit = view().setFloat64(pointer.toInt(), value, true)
}
