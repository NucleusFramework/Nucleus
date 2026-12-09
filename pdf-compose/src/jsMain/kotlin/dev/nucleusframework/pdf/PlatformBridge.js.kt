@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.nucleusframework.pdf

import kotlinx.coroutines.await
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.Float32Array
import org.khronos.webgl.Int32Array
import org.khronos.webgl.Int8Array
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.Promise

// FloatArray ⇄ Float32Array, IntArray ⇄ Int32Array and ByteArray ⇄ Int8Array share
// runtime representation on Kotlin/JS (IR) — reinterpret directly, no copy.

// A copy: the buffer is transferred to the worker, which detaches it. The ByteArray's own buffer
// would leave the caller's array empty, and opening the same bytes again (a retry with the
// password) failed with "ArrayBuffer at index 0 is already detached".
internal actual fun ByteArray.toJsArrayBuffer(): ArrayBuffer = Int8Array(this.unsafeCast<Int8Array>()).buffer

internal actual fun Float32Array.toSharedFloatArray(): FloatArray = this.unsafeCast<FloatArray>()

internal actual fun Int32Array.toSharedIntArray(): IntArray = this.unsafeCast<IntArray>()

internal actual suspend fun <T : JsAny> Promise<JsAny?>.awaitTyped(): T = this.await().unsafeCast<T>()

@OptIn(org.jetbrains.skiko.InternalSkikoApi::class)
internal actual suspend fun awaitSkiko(): JsAny =
    org.jetbrains.skiko.wasm.awaitSkiko
        .await()
