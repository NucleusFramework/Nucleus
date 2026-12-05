package dev.nucleusframework.webview.web

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Who destroys the Android WebView when its composable leaves (Nucleus#1000). */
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
