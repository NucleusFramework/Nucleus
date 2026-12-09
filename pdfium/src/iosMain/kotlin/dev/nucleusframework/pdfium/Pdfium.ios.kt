@file:OptIn(ExperimentalForeignApi::class)
@file:Suppress("MagicNumber")

package dev.nucleusframework.pdfium

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.DoubleVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.ShortVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.pointed
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toLong
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.posix.calloc
import platform.posix.memcpy
import platform.posix.memset

internal actual typealias ExternalSymbolName = kotlin.native.SymbolName

/** PDFium's static library is linked into the binary (the pdfium cinterop). */
public actual object PdfiumLibrary {
    /** Nothing to load: the library is part of the binary. */
    public actual fun ensureLoaded(): Unit = Unit
}

/** Kotlin/Native: the C heap, through posix (64-bit pointers on every iOS target). */
@Suppress("TooManyFunctions") // One accessor per C type: a table, not a design smell.
public actual object PdfiumMemory {
    public actual val pointerSize: Int = 8

    /** Allocates [size] zeroed bytes; 0 when [size] is not positive. */
    public actual fun alloc(size: Int): Long = if (size <= 0) 0L else calloc(1u, size.toULong()).toLong()

    /** Frees what [alloc] returned; 0 is ignored. */
    public actual fun free(pointer: Long) {
        platform.posix.free(pointer.toCPointer<ByteVar>())
    }

    /** Copies [length] bytes at [pointer] into [destination] from [offset]. */
    public actual fun read(
        pointer: Long,
        destination: ByteArray,
        offset: Int,
        length: Int,
    ) {
        require(offset >= 0 && length >= 0 && offset + length <= destination.size) { "Out of the array's bounds" }
        if (length > 0) {
            destination.usePinned { memcpy(it.addressOf(offset), pointer.toCPointer<ByteVar>(), length.toULong()) }
        }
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
            source.usePinned { memcpy(pointer.toCPointer<ByteVar>(), it.addressOf(offset), length.toULong()) }
        }
    }

    /** Sets [length] bytes at [pointer] to [value]. */
    public actual fun fill(
        pointer: Long,
        value: Int,
        length: Int,
    ) {
        if (length > 0) memset(pointer.toCPointer<ByteVar>(), value, length.toULong())
    }

    /** The 32-bit int at [pointer]. */
    public actual fun getInt(pointer: Long): Int = pointer.toCPointer<IntVar>()!!.pointed.value

    /** Writes the 32-bit [value] at [pointer]. */
    public actual fun setInt(
        pointer: Long,
        value: Int,
    ) {
        pointer.toCPointer<IntVar>()!!.pointed.value = value
    }

    /** The float at [pointer]. */
    public actual fun getFloat(pointer: Long): Float = pointer.toCPointer<FloatVar>()!!.pointed.value

    /** The double at [pointer]. */
    public actual fun getDouble(pointer: Long): Double = pointer.toCPointer<DoubleVar>()!!.pointed.value

    /** The pointer stored at [pointer]. */
    public actual fun getPointer(pointer: Long): Long = pointer.toCPointer<LongVar>()!!.pointed.value

    /** `unsigned long` is 64-bit on every iOS target (LP64). */
    public actual val cLongSize: Int = 8

    /** The `int8_t` at [pointer]. */
    public actual fun getByte(pointer: Long): Byte = pointer.toCPointer<ByteVar>()!!.pointed.value

    /** Writes the `int8_t` [value] at [pointer]. */
    public actual fun setByte(
        pointer: Long,
        value: Byte,
    ) {
        pointer.toCPointer<ByteVar>()!!.pointed.value = value
    }

    /** The `int16_t` at [pointer]. */
    public actual fun getShort(pointer: Long): Short = pointer.toCPointer<ShortVar>()!!.pointed.value

    /** Writes the `int16_t` [value] at [pointer]. */
    public actual fun setShort(
        pointer: Long,
        value: Short,
    ) {
        pointer.toCPointer<ShortVar>()!!.pointed.value = value
    }

    /** The `int64_t` at [pointer]. */
    public actual fun getLong(pointer: Long): Long = pointer.toCPointer<LongVar>()!!.pointed.value

    /** Writes the `int64_t` [value] at [pointer]. */
    public actual fun setLong(
        pointer: Long,
        value: Long,
    ) {
        pointer.toCPointer<LongVar>()!!.pointed.value = value
    }

    /** Writes the `float` [value] at [pointer]. */
    public actual fun setFloat(
        pointer: Long,
        value: Float,
    ) {
        pointer.toCPointer<FloatVar>()!!.pointed.value = value
    }

    /** Writes the `double` [value] at [pointer]. */
    public actual fun setDouble(
        pointer: Long,
        value: Double,
    ) {
        pointer.toCPointer<DoubleVar>()!!.pointed.value = value
    }
}
