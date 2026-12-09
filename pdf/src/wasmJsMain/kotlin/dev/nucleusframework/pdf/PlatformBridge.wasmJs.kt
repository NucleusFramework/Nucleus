@file:OptIn(UnsafeWasmMemoryApi::class, ExperimentalWasmJsInterop::class)

package dev.nucleusframework.pdf

import kotlinx.coroutines.await
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.Float32Array
import org.khronos.webgl.Int32Array
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.Promise
import kotlin.wasm.unsafe.Pointer
import kotlin.wasm.unsafe.UnsafeWasmMemoryApi
import kotlin.wasm.unsafe.withScopedMemoryAllocator

// Kotlin/Wasm owns its own linear memory, separate from the JS engine heap where typed arrays
// live: every conversion here is a copy. Not through the stdlib's Int8Array.toByteArray() and
// friends, which cross into JS once per element (44 ms for one 1240 x 1754 render, 1.5 ms to hand
// a small PDF to the worker): the bytes go in one block through Kotlin's own linear memory, read
// or written there by plain wasm loads and stores.

internal actual fun ByteArray.toJsArrayBuffer(): ArrayBuffer {
    val bytes = this
    if (bytes.isEmpty()) return ArrayBuffer(0)
    return withScopedMemoryAllocator { allocator ->
        val at = allocator.allocate(bytes.size)
        for (i in bytes.indices) (at + i).storeByte(bytes[i])
        sliceOfWasmMemory(at.address.toInt(), bytes.size)
    }
}

internal actual fun ArrayBuffer.toByteArray(): ByteArray {
    val size = byteLength
    val out = ByteArray(size)
    if (size == 0) return out
    withScopedMemoryAllocator { allocator ->
        val at = allocator.allocate(size)
        copyIntoWasmMemory(this, 0, size, at.address.toInt())
        for (i in 0 until size) out[i] = (at + i).loadByte()
    }
    return out
}

internal actual fun Float32Array.toSharedFloatArray(): FloatArray {
    val out = FloatArray(length)
    if (out.isEmpty()) return out
    withScopedMemoryAllocator { allocator ->
        val at = allocator.allocate(out.size * Float.SIZE_BYTES)
        copyIntoWasmMemory(buffer, byteOffset, out.size * Float.SIZE_BYTES, at.address.toInt())
        for (i in out.indices) out[i] = Float.fromBits(at.word(i).loadInt())
    }
    return out
}

internal actual fun Int32Array.toSharedIntArray(): IntArray {
    val out = IntArray(length)
    if (out.isEmpty()) return out
    withScopedMemoryAllocator { allocator ->
        val at = allocator.allocate(out.size * Int.SIZE_BYTES)
        copyIntoWasmMemory(buffer, byteOffset, out.size * Int.SIZE_BYTES, at.address.toInt())
        for (i in out.indices) out[i] = at.word(i).loadInt()
    }
    return out
}

internal actual suspend fun <T : JsAny> Promise<JsAny?>.awaitTyped(): T = this.await<JsAny?>()!!.unsafeCast<T>()

private fun Pointer.word(index: Int): Pointer = this + index * Int.SIZE_BYTES

/** Copies [length] bytes of [source] from [offset] to [address] of Kotlin's linear memory. */
@Suppress("UnusedParameter") // read by the js() body
private fun copyIntoWasmMemory(
    source: ArrayBuffer,
    offset: Int,
    length: Int,
    address: Int,
): Unit = js("new Uint8Array(wasmExports.memory.buffer, address, length).set(new Uint8Array(source, offset, length))")

/** A new ArrayBuffer holding [length] bytes at [address] of Kotlin's linear memory. */
@Suppress("UnusedParameter") // read by the js() body
private fun sliceOfWasmMemory(
    address: Int,
    length: Int,
): ArrayBuffer = js("wasmExports.memory.buffer.slice(address, address + length)")
