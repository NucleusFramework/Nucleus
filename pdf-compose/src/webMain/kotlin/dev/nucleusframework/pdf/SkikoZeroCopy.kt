@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.nucleusframework.pdf

import org.jetbrains.skia.impl.NativePointer
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.Int8Array
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny

/**
 * Copies a (worker-transferred) [ArrayBuffer] into Skia's wasm memory at [address], the pixels
 * of a bitmap Skia allocated: `Int8Array.set` over Skia's memory buffer, the one copy there is
 * between two wasm heaps (pattern from coil3.decode.WebWorker).
 */
internal suspend fun ArrayBuffer.copyIntoSkiko(address: NativePointer) {
    val skikoMemory = getSkikoMemory(awaitSkiko())
    skikoMemory.set(this, address)
}

internal expect suspend fun awaitSkiko(): JsAny

@Suppress("UnusedParameter") // read by the js() body
private fun getSkikoMemory(skikoWasm: JsAny): ArrayBuffer = js("skikoWasm.wasmExports.memory.buffer")

private fun ArrayBuffer.set(
    data: ArrayBuffer,
    offset: NativePointer,
) {
    Int8Array(this).set(Int8Array(data), offset)
}
