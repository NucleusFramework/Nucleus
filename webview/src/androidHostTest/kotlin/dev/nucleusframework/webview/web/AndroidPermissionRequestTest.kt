package dev.nucleusframework.webview.web

import android.net.Uri
import android.webkit.PermissionRequest
import dev.nucleusframework.webview.permission.WebPermissionRequest
import dev.nucleusframework.webview.permission.WebPermissionResource
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** Media permission requests on Android (Nucleus#1001). */
class AndroidPermissionRequestTest {
    private class FakePermissionRequest(
        private val rawResources: Array<String>,
    ) : PermissionRequest() {
        val granted = mutableListOf<Array<String>>()
        var denyCount = 0

        override fun getOrigin(): Uri? = null

        override fun getResources(): Array<String> = rawResources

        override fun grant(resources: Array<String>) {
            granted += resources
        }

        override fun deny() {
            denyCount++
        }
    }

    @Test
    fun mapsCameraAndMicrophoneAndIgnoresUnknownResources() {
        val (mapped, matched) =
            mapAndroidPermissionResources(
                arrayOf(
                    PermissionRequest.RESOURCE_VIDEO_CAPTURE,
                    PermissionRequest.RESOURCE_AUDIO_CAPTURE,
                    PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID,
                ),
            )
        assertEquals(setOf(WebPermissionResource.Camera, WebPermissionResource.Microphone), mapped)
        assertContentEquals(
            arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE, PermissionRequest.RESOURCE_AUDIO_CAPTURE),
            matched,
        )
    }

    @Test
    fun nullHandlerDeniesRequest() {
        val raw = FakePermissionRequest(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
        AndroidPermissionRequests { it() }.handle(raw, null)
        assertEquals(1, raw.denyCount)
        assertEquals(0, raw.granted.size)
    }

    @Test
    fun unknownOnlyResourcesAreDeniedWithoutInvokingHandler() {
        val raw = FakePermissionRequest(arrayOf(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID))
        var called = false
        AndroidPermissionRequests { it() }.handle(raw) {
            called = true
            it.grant()
        }
        assertEquals(false, called)
        assertEquals(1, raw.denyCount)
    }

    @Test
    fun grantAndDenyAreIdempotent() {
        val raw = FakePermissionRequest(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
        AndroidPermissionRequests { it() }.handle(raw) { req ->
            req.grant()
            req.grant()
            req.deny()
        }
        assertEquals(1, raw.granted.size)
        assertContentEquals(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE), raw.granted.single())
        assertEquals(0, raw.denyCount)
    }

    @Test
    fun throwingHandlerDeniesRequest() {
        val raw = FakePermissionRequest(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
        AndroidPermissionRequests { it() }.handle(raw) {
            error("boom")
        }
        assertEquals(1, raw.denyCount)
        assertEquals(0, raw.granted.size)
    }

    @Test
    fun denyAllDeniesPendingRequestsAndCancelSkipsThem() {
        val manager = AndroidPermissionRequests { it() }
        val open = FakePermissionRequest(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
        val canceled = FakePermissionRequest(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
        var heldCanceled: WebPermissionRequest? = null

        manager.handle(open) { /* left pending */ }
        manager.handle(canceled) { heldCanceled = it }
        manager.cancel(canceled)
        heldCanceled?.grant()
        manager.denyAll()

        assertEquals(1, open.denyCount)
        assertEquals(0, canceled.denyCount)
        assertEquals(0, canceled.granted.size)
    }
}
