package dev.nucleusframework.webview.web

import android.net.Uri
import android.webkit.ValueCallback
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** `<input type=file>` on Android (#1002): accept filters and WebView's exactly-once callback. */
class AndroidFileChooserTest {
    private val extensions = mapOf("pdf" to "application/pdf", "png" to "image/png")

    private fun accepted(vararg acceptTypes: String) = acceptedMimeTypes(acceptTypes.toList()) { extensions[it] }

    @Test
    fun noAcceptAttributeAllowsAnything() {
        assertEquals(emptyList(), accepted())
        assertEquals(emptyList(), accepted(""))
    }

    @Test
    fun mimeTypesAndExtensionsAreMapped() {
        assertEquals(listOf("image/*", "application/pdf"), accepted("image/*", ".pdf"))
    }

    @Test
    fun aSingleCommaSeparatedEntryIsSplit() {
        assertEquals(listOf("image/*", "application/pdf"), accepted(" Image/* , .PDF "))
    }

    @Test
    fun duplicatesAreDropped() {
        assertEquals(listOf("image/png"), accepted("image/png", ".png"))
    }

    @Test
    fun anUnknownExtensionWidensToAnything() {
        // Filtering on the known types alone would hide the files the page asked for.
        assertEquals(emptyList(), accepted("image/*", ".heic2"))
    }

    @Test
    fun aWildcardWidensToAnything() {
        assertEquals(emptyList(), accepted("image/*", "*/*"))
    }

    @Test
    fun eachRequestIsAnsweredExactlyOnce() {
        val callbacks = FileChooserCallbacks()
        val answers = mutableListOf<Array<Uri>?>()
        val picked = emptyArray<Uri>()

        callbacks.begin(ValueCallback { answers += it })
        assertTrue(callbacks.isPending)
        callbacks.complete(picked)
        callbacks.complete(null)

        assertEquals(1, answers.size)
        assertSame(picked, answers.single())
        assertFalse(callbacks.isPending)
    }

    @Test
    fun aNewRequestCancelsTheOneStillOpen() {
        val callbacks = FileChooserCallbacks()
        val first = mutableListOf<Array<Uri>?>()
        val second = mutableListOf<Array<Uri>?>()

        callbacks.begin(ValueCallback { first += it })
        callbacks.begin(ValueCallback { second += it })
        callbacks.complete(null)

        assertEquals(1, first.size)
        assertNull(first.single())
        assertEquals(1, second.size)
    }

    @Test
    fun aResultWithNoRequestIsIgnored() {
        FileChooserCallbacks().complete(null)
    }
}
