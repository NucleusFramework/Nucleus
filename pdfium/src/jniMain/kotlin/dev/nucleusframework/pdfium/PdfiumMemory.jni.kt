@file:Suppress("MatchingDeclarationName")

package dev.nucleusframework.pdfium

/** JVM + Android: the C heap, through `pdfium_jni.c` in libnucleus_pdfium. */
@Suppress("TooManyFunctions") // One accessor per C type: a table, not a design smell.
public actual object PdfiumMemory {
    public actual val pointerSize: Int by lazy {
        PdfiumLibrary.ensureLoaded()
        nPointerSize()
    }

    /** Allocates [size] zeroed bytes; 0 when [size] is not positive. */
    public actual fun alloc(size: Int): Long = if (size <= 0) 0L else nAlloc(size)

    /** Frees what [alloc] returned; 0 is ignored. */
    public actual fun free(pointer: Long) {
        if (pointer != 0L) nFree(pointer)
    }

    /** Copies [length] bytes at [pointer] into [destination] from [offset]. */
    public actual fun read(
        pointer: Long,
        destination: ByteArray,
        offset: Int,
        length: Int,
    ) {
        require(offset >= 0 && length >= 0 && offset + length <= destination.size) { "Out of the array's bounds" }
        if (length > 0) nRead(pointer, destination, offset, length)
    }

    /** Copies [length] bytes of [source] from [offset] to [pointer]. */
    public actual fun write(
        pointer: Long,
        source: ByteArray,
        offset: Int,
        length: Int,
    ) {
        require(offset >= 0 && length >= 0 && offset + length <= source.size) { "Out of the array's bounds" }
        if (length > 0) nWrite(pointer, source, offset, length)
    }

    /** Sets [length] bytes at [pointer] to [value]. */
    public actual fun fill(
        pointer: Long,
        value: Int,
        length: Int,
    ) {
        if (length > 0) nFill(pointer, value, length)
    }

    /** The 32-bit int at [pointer]. */
    public actual fun getInt(pointer: Long): Int = nGetInt(pointer)

    /** Writes the 32-bit [value] at [pointer]. */
    public actual fun setInt(
        pointer: Long,
        value: Int,
    ): Unit = nSetInt(pointer, value)

    /** The float at [pointer]. */
    public actual fun getFloat(pointer: Long): Float = nGetFloat(pointer)

    /** The double at [pointer]. */
    public actual fun getDouble(pointer: Long): Double = nGetDouble(pointer)

    /** The pointer stored at [pointer]. */
    public actual fun getPointer(pointer: Long): Long = nGetPointer(pointer)

    /** `sizeof(unsigned long)` of this platform's C compiler. */
    public actual val cLongSize: Int by lazy {
        PdfiumLibrary.ensureLoaded()
        nCLongSize()
    }

    /** The `int8_t` at [pointer]. */
    public actual fun getByte(pointer: Long): Byte = nGetByte(pointer)

    /** Writes the `int8_t` [value] at [pointer]. */
    public actual fun setByte(
        pointer: Long,
        value: Byte,
    ): Unit = nSetByte(pointer, value)

    /** The `int16_t` at [pointer]. */
    public actual fun getShort(pointer: Long): Short = nGetShort(pointer)

    /** Writes the `int16_t` [value] at [pointer]. */
    public actual fun setShort(
        pointer: Long,
        value: Short,
    ): Unit = nSetShort(pointer, value)

    /** The `int64_t` at [pointer]. */
    public actual fun getLong(pointer: Long): Long = nGetLong(pointer)

    /** Writes the `int64_t` [value] at [pointer]. */
    public actual fun setLong(
        pointer: Long,
        value: Long,
    ): Unit = nSetLong(pointer, value)

    /** Writes the `float` [value] at [pointer]. */
    public actual fun setFloat(
        pointer: Long,
        value: Float,
    ): Unit = nSetFloat(pointer, value)

    /** Writes the `double` [value] at [pointer]. */
    public actual fun setDouble(
        pointer: Long,
        value: Double,
    ): Unit = nSetDouble(pointer, value)

    @JvmStatic private external fun nCLongSize(): Int

    @JvmStatic private external fun nGetByte(pointer: Long): Byte

    @JvmStatic private external fun nSetByte(
        pointer: Long,
        value: Byte,
    )

    @JvmStatic private external fun nGetShort(pointer: Long): Short

    @JvmStatic private external fun nSetShort(
        pointer: Long,
        value: Short,
    )

    @JvmStatic private external fun nGetLong(pointer: Long): Long

    @JvmStatic private external fun nSetLong(
        pointer: Long,
        value: Long,
    )

    @JvmStatic private external fun nSetFloat(
        pointer: Long,
        value: Float,
    )

    @JvmStatic private external fun nSetDouble(
        pointer: Long,
        value: Double,
    )

    @JvmStatic private external fun nPointerSize(): Int

    @JvmStatic private external fun nAlloc(size: Int): Long

    @JvmStatic private external fun nFree(pointer: Long)

    @JvmStatic private external fun nRead(
        pointer: Long,
        destination: ByteArray,
        offset: Int,
        length: Int,
    )

    @JvmStatic private external fun nWrite(
        pointer: Long,
        source: ByteArray,
        offset: Int,
        length: Int,
    )

    @JvmStatic private external fun nFill(
        pointer: Long,
        value: Int,
        length: Int,
    )

    @JvmStatic private external fun nGetInt(pointer: Long): Int

    @JvmStatic private external fun nSetInt(
        pointer: Long,
        value: Int,
    )

    @JvmStatic private external fun nGetFloat(pointer: Long): Float

    @JvmStatic private external fun nGetDouble(pointer: Long): Double

    @JvmStatic private external fun nGetPointer(pointer: Long): Long
}
