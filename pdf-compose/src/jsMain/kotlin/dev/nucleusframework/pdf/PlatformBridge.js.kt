@file:OptIn(ExperimentalWasmJsInterop::class)

package dev.nucleusframework.pdf

import kotlinx.coroutines.await
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny

@OptIn(org.jetbrains.skiko.InternalSkikoApi::class)
internal actual suspend fun awaitSkiko(): JsAny =
    org.jetbrains.skiko.wasm.awaitSkiko
        .await()
