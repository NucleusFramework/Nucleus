package dev.nucleusframework.webview.web

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Who destroys the WebView when its composable leaves (Nucleus#1000, #1033). */
class WebViewFactoryOwnershipTest {
    @Test
    fun theDefaultFactoryIsRecognisedSoItsWebViewsAreDestroyed() {
        // WebView passes `LocalWebViewFactory.current ?: ::defaultWebViewFactory`, a new reference.
        val fromCommonCode: ((WebViewFactoryParam) -> NativeWebView)? = null
        assertTrue(isDefaultWebViewFactory(fromCommonCode ?: ::defaultWebViewFactory))
    }

    @Test
    fun anAppFactoryIsNotSoItsWebViewsStayAlive() {
        assertFalse(isDefaultWebViewFactory { param -> defaultWebViewFactory(param) })
        assertFalse(isDefaultWebViewFactory(::appFactory))
    }

    private fun appFactory(param: WebViewFactoryParam): NativeWebView = defaultWebViewFactory(param)
}
