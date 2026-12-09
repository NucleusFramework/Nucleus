@file:Suppress("TooManyFunctions")

package dev.nucleusframework.pdfium

/**
 * Native memory for PDFium's buffers and out-parameters: the C heap on JVM, Android and iOS,
 * pdfium.wasm's linear memory on js. Pointers are `Long`s, as in every generated function.
 * Nothing checks bounds: reading or writing past an allocation corrupts the heap.
 */
@Suppress("TooManyFunctions") // One accessor per C type: a table, not a design smell.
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

    /** The size of a C `unsigned long`: 8, or 4 on Windows, 32-bit Android and wasm. */
    public val cLongSize: Int

    /** The `int8_t` at [pointer]. */
    public fun getByte(pointer: Long): Byte

    /** Writes the `int8_t` [value] at [pointer]. */
    public fun setByte(
        pointer: Long,
        value: Byte,
    )

    /** The `int16_t` at [pointer]. */
    public fun getShort(pointer: Long): Short

    /** Writes the `int16_t` [value] at [pointer]. */
    public fun setShort(
        pointer: Long,
        value: Short,
    )

    /** The `int64_t` at [pointer]. */
    public fun getLong(pointer: Long): Long

    /** Writes the `int64_t` [value] at [pointer]. */
    public fun setLong(
        pointer: Long,
        value: Long,
    )

    /** Writes the `float` [value] at [pointer]. */
    public fun setFloat(
        pointer: Long,
        value: Float,
    )

    /** Writes the `double` [value] at [pointer]. */
    public fun setDouble(
        pointer: Long,
        value: Double,
    )
}

/** Writes the pointer [value] at [pointer] ([PdfiumMemory.pointerSize] bytes). */
public fun PdfiumMemory.setPointer(
    pointer: Long,
    value: Long,
) {
    if (pointerSize == Long.SIZE_BYTES) setLong(pointer, value) else setInt(pointer, value.toInt())
}

/** The `unsigned long` at [pointer] ([PdfiumMemory.cLongSize] bytes), zero-extended. */
public fun PdfiumMemory.getCLong(pointer: Long): Long =
    if (cLongSize == Long.SIZE_BYTES) getLong(pointer) else getInt(pointer).toLong() and UINT_MASK

/** Writes the `unsigned long` [value] at [pointer] ([PdfiumMemory.cLongSize] bytes). */
public fun PdfiumMemory.setCLong(
    pointer: Long,
    value: Long,
) {
    if (cLongSize == Long.SIZE_BYTES) setLong(pointer, value) else setInt(pointer, value.toInt())
}

/** The `size_t` at [pointer] ([PdfiumMemory.pointerSize] bytes), zero-extended. */
public fun PdfiumMemory.getSize(pointer: Long): Long =
    if (pointerSize == Long.SIZE_BYTES) getLong(pointer) else getInt(pointer).toLong() and UINT_MASK

/** Writes the `size_t` [value] at [pointer] ([PdfiumMemory.pointerSize] bytes). */
public fun PdfiumMemory.setSize(
    pointer: Long,
    value: Long,
): Unit = setPointer(pointer, value)

private const val UINT_MASK = 0xFFFFFFFFL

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

/** A NUL-terminated UTF-16LE copy of [string] (an `FPDF_WIDESTRING`), freed by the caller; 0 for null. */
public fun PdfiumMemory.allocUtf16(string: String?): Long {
    if (string == null) return 0L
    val bytes = ByteArray((string.length + 1) * Char.SIZE_BYTES)
    string.forEachIndexed { i, c ->
        bytes[i * Char.SIZE_BYTES] = (c.code and BYTE_MASK).toByte()
        bytes[i * Char.SIZE_BYTES + 1] = (c.code shr Byte.SIZE_BITS).toByte()
    }
    val pointer = alloc(bytes.size)
    check(pointer != 0L) { "Out of native memory (${bytes.size} bytes)" }
    write(pointer, bytes)
    return pointer
}

/** The NUL-terminated byte string at [pointer], each byte a Latin-1 character, at most [limit] of them. */
public fun PdfiumMemory.readCString(
    pointer: Long,
    limit: Int = Int.MAX_VALUE,
): String {
    if (pointer == 0L) return ""
    val out = StringBuilder()
    while (out.length < limit) {
        val b = getByte(pointer + out.length).toInt() and BYTE_MASK
        if (b == 0) break
        out.append(b.toChar())
    }
    return out.toString()
}

/** The NUL-terminated UTF-16LE string at [pointer] (an `FPDF_WIDESTRING`), at most [limit] units. */
public fun PdfiumMemory.readWideString(
    pointer: Long,
    limit: Int = Int.MAX_VALUE,
): String {
    if (pointer == 0L) return ""
    var units = 0
    while (units < limit && getShort(pointer + units.toLong() * Char.SIZE_BYTES) != 0.toShort()) units++
    return readUtf16(pointer, units)
}
