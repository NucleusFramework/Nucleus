package dev.nucleusframework.webview.web

import android.os.Handler
import android.os.Looper
import android.webkit.PermissionRequest
import dev.nucleusframework.webview.permission.WebPermissionRequest
import dev.nucleusframework.webview.permission.WebPermissionResource
import dev.nucleusframework.webview.util.KLogger
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal fun mapAndroidPermissionResources(
    androidResources: Array<String>?,
): Pair<Set<WebPermissionResource>, Array<String>> {
    if (androidResources.isNullOrEmpty()) return emptySet<WebPermissionResource>() to emptyArray()
    val mapped = linkedSetOf<WebPermissionResource>()
    val matched = mutableListOf<String>()
    for (resource in androidResources) {
        when (resource) {
            PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                mapped += WebPermissionResource.Camera
                matched += resource
            }
            PermissionRequest.RESOURCE_AUDIO_CAPTURE -> {
                mapped += WebPermissionResource.Microphone
                matched += resource
            }
        }
    }
    return mapped to matched.toTypedArray()
}

internal class AndroidPermissionRequests(
    private val runOnUiThread: (() -> Unit) -> Unit = ::dispatchToAndroidMain,
) {
    private val pending =
        Collections.synchronizedMap(IdentityHashMap<PermissionRequest, PendingRequest>())

    fun handle(
        request: PermissionRequest,
        handler: ((WebPermissionRequest) -> Unit)?,
    ) {
        val (resources, matchedAndroidResources) = mapAndroidPermissionResources(request.resources)
        if (handler == null || resources.isEmpty()) {
            request.deny()
            return
        }
        val origin = request.origin?.toString().orEmpty()
        val pendingRequest =
            PendingRequest(
                raw = request,
                origin = origin,
                resources = resources,
                matchedAndroidResources = matchedAndroidResources,
            )
        pending[request] = pendingRequest
        runCatching { handler(pendingRequest) }.onFailure {
            KLogger.e(it, tag = "WebView") { "onPermissionRequest handler threw for $origin" }
            pendingRequest.deny()
        }
    }

    fun cancel(request: PermissionRequest) {
        pending.remove(request)?.markDecided()
    }

    fun denyAll() {
        val snapshot =
            synchronized(pending) {
                val values = pending.values.toList()
                pending.clear()
                values
            }
        snapshot.forEach { it.deny() }
    }

    private inner class PendingRequest(
        private val raw: PermissionRequest,
        override val origin: String,
        override val resources: Set<WebPermissionResource>,
        private val matchedAndroidResources: Array<String>,
    ) : WebPermissionRequest {
        private val decided = AtomicBoolean(false)

        fun markDecided() {
            decided.set(true)
        }

        override fun grant() {
            if (!decided.compareAndSet(false, true)) return
            pending.remove(raw)
            runOnUiThread { raw.grant(matchedAndroidResources) }
        }

        override fun deny() {
            if (!decided.compareAndSet(false, true)) return
            pending.remove(raw)
            runOnUiThread { raw.deny() }
        }
    }
}

private fun dispatchToAndroidMain(block: () -> Unit) {
    val mainLooper = Looper.getMainLooper()
    if (Looper.myLooper() == mainLooper) {
        block()
    } else {
        Handler(mainLooper).post(block)
    }
}
