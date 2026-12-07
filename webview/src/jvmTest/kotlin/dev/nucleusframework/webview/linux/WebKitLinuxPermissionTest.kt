package dev.nucleusframework.webview.linux

import dev.nucleusframework.webview.permission.WebPermissionResource
import dev.nucleusframework.webview.web.linux.WebKitLinuxBridge
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Unit tests for WebKitGTK permission resource decoding and bridge dispatch (Nucleus#1001). */
class WebKitLinuxPermissionTest {
    @Test
    fun decodesPermissionBitmask() {
        assertEquals(emptySet(), WebKitLinuxBridge.decodePermissionResources(0))
        assertEquals(setOf(WebPermissionResource.Camera), WebKitLinuxBridge.decodePermissionResources(1 shl 0))
        assertEquals(setOf(WebPermissionResource.Microphone), WebKitLinuxBridge.decodePermissionResources(1 shl 1))
        assertEquals(setOf(WebPermissionResource.DisplayCapture), WebKitLinuxBridge.decodePermissionResources(1 shl 2))
        assertEquals(
            setOf(
                WebPermissionResource.Camera,
                WebPermissionResource.Microphone,
                WebPermissionResource.DisplayCapture,
            ),
            WebKitLinuxBridge.decodePermissionResources((1 shl 0) or (1 shl 1) or (1 shl 2)),
        )
    }

    @Test
    fun returnsFalseWhenNoHandlerOrEmptyResources() {
        val handle = 999_001L
        try {
            assertFalse(WebKitLinuxBridge.nativeOnPermissionRequest(handle, 1L, "https://example.com", 1 shl 1))
            var invoked = false
            WebKitLinuxBridge.setPermissionHandler(handle) { invoked = true }
            assertFalse(WebKitLinuxBridge.nativeOnPermissionRequest(handle, 2L, "https://example.com", 0))
            assertFalse(invoked)
        } finally {
            WebKitLinuxBridge.clearHandle(handle)
        }
    }

    @Test
    fun dispatchesToInstalledHandlerAndClearsOnHandleClear() {
        val handle = 999_002L
        try {
            var seenOrigin = ""
            var seenResources = emptySet<WebPermissionResource>()
            WebKitLinuxBridge.setPermissionHandler(handle) { req ->
                seenOrigin = req.origin
                seenResources = req.resources
            }
            val handled =
                WebKitLinuxBridge.nativeOnPermissionRequest(
                    handle,
                    10L,
                    "https://meet.example.com",
                    (1 shl 0) or (1 shl 1),
                )
            assertTrue(handled)
            assertEquals("https://meet.example.com", seenOrigin)
            assertEquals(setOf(WebPermissionResource.Camera, WebPermissionResource.Microphone), seenResources)

            WebKitLinuxBridge.clearHandle(handle)
            assertFalse(
                WebKitLinuxBridge.nativeOnPermissionRequest(handle, 11L, "https://meet.example.com", 1 shl 0),
            )
        } finally {
            WebKitLinuxBridge.clearHandle(handle)
        }
    }
}
