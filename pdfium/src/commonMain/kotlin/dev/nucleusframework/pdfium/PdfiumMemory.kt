package dev.nucleusframework.pdfium

/**
 * Native memory for PDFium's buffers and out-parameters: the C heap on JVM, Android and iOS,
 * pdfium.wasm's linear memory on js. Pointers are `Long`s, as in every generated function.
 * Nothing checks bounds: reading or writing past an allocation corrupts the heap.
 */
public expect object PdfiumMemory {
    /** The size of a C pointer: 8, or 4 on 32-bit Android and wasm. */
    public val pointerSize: Int

    /** Allocates [size] zeroed bytes; 0 when [size] is not positive or memory runs out. */
    public fun alloc(size: Int): Long

    /** Frees memory from [alloc]. Accepts 0. */
    public fun free(pointer: Long)

    /** Copies [length] bytes at [pointer] into [destination] from [offset]. */
    public fun read(
        pointer: Long,
        destination: ByteArray,
        offset: Int = 0,
        length: Int = destination.size - offset,
    )

    /** Copies [length] bytes of [source] from [offset] to [pointer]. */
    public fun write(
        pointer: Long,
        source: ByteArray,
        offset: Int = 0,
        length: Int = source.size - offset,
    )

    /** Sets [length] bytes at [pointer] to [value]. */
    public fun fill(
        pointer: Long,
        value: Int,
        length: Int,
    )

    /** The `int32_t` at [pointer]. */
    public fun getInt(pointer: Long): Int

    /** Writes the `int32_t` [value] at [pointer]. */
    public fun setInt(
        pointer: Long,
        value: Int,
    )

    /** The `float` at [pointer]. */
    public fun getFloat(pointer: Long): Float

    /** The `double` at [pointer]. */
    public fun getDouble(pointer: Long): Double

    /** The pointer stored at [pointer] ([pointerSize] bytes). */
    public fun getPointer(pointer: Long): Long
}

/** Allocates [size] zeroed bytes, runs [block] with them and frees them; throws when out of memory. */
public inline fun <R> PdfiumMemory.withAlloc(
    size: Int,
    block: (pointer: Long) -> R,
): R {
    val pointer = alloc(size)
    check(pointer != 0L || size <= 0) { "Out of native memory ($size bytes)" }
    try {
        return block(pointer)
    } finally {
        free(pointer)
    }
}

/** A copy of the [length] bytes at [pointer]. */
public fun PdfiumMemory.readBytes(
    pointer: Long,
    length: Int,
): ByteArray = ByteArray(length).also { if (length > 0) read(pointer, it) }

/** The [units] UTF-16LE code units at [pointer] (PDFium's `FPDF_WCHAR` text), as a String. */
public fun PdfiumMemory.readUtf16(
    pointer: Long,
    units: Int,
): String {
    if (units <= 0) return ""
    val bytes = readBytes(pointer, units * Char.SIZE_BYTES)
    val chars =
        CharArray(units) { i ->
            val low = bytes[i * Char.SIZE_BYTES].toInt() and BYTE_MASK
            val high = bytes[i * Char.SIZE_BYTES + 1].toInt() and BYTE_MASK
            (low or (high shl Byte.SIZE_BITS)).toChar()
        }
    return chars.concatToString()
}

/** A NUL-terminated UTF-8 copy of [string] (an `FPDF_BYTESTRING`), freed by the caller; 0 for null. */
public fun PdfiumMemory.allocUtf8(string: String?): Long {
    if (string == null) return 0L
    val bytes = string.encodeToByteArray()
    val pointer = alloc(bytes.size + 1)
    check(pointer != 0L) { "Out of native memory (${bytes.size + 1} bytes)" }
    write(pointer, bytes)
    return pointer
}

private const val BYTE_MASK = 0xFF
