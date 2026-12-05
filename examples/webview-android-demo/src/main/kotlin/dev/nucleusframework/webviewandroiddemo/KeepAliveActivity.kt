package dev.nucleusframework.webviewandroiddemo

import android.os.Bundle
import android.util.Log
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nucleusframework.webview.web.LocalWebViewFactory
import dev.nucleusframework.webview.web.WebView
import dev.nucleusframework.webview.web.WebViewFactoryParam
import dev.nucleusframework.webview.web.rememberWebViewStateWithHTMLData

/**
 * An app-held `android.webkit.WebView`, supplied through [LocalWebViewFactory], on a screen the
 * "toggle" line swaps for another one and back, as a navigation would (#1000). The page draws a
 * random id when it loads and counts taps: `document.title` = `page:<id>:<taps>`, shown above the
 * page and logged as `KEEP TITLE …` under the `WebViewDemo` tag. Coming back to the WebView must
 * show the same id and count (same page, not reloaded) in a working WebView.
 */
class KeepAliveActivity : ComponentActivity() {
    private var kept: WebView? = null

    private fun keptWebView(param: WebViewFactoryParam): WebView =
        kept?.also { Log.i(TAG, "KEEP FACTORY reused") }
            ?: WebView(param.context).also {
                kept = it
                Log.i(TAG, "KEEP FACTORY created")
            }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            var showWeb by rememberSaveable { mutableStateOf(true) }
            Column(Modifier.fillMaxSize().systemBarsPadding()) {
                BasicText(
                    "toggle",
                    Modifier.fillMaxWidth().clickable { showWeb = !showWeb }.padding(16.dp),
                )
                if (showWeb) {
                    // A new state per visit, as a navigation destination would have.
                    val state = rememberWebViewStateWithHTMLData(PAGE)
                    val title = state.pageTitle.orEmpty()
                    LaunchedEffect(title) { Log.i(TAG, "KEEP TITLE $title") }
                    BasicText("title: $title", Modifier.padding(8.dp))
                    CompositionLocalProvider(LocalWebViewFactory provides ::keptWebView) {
                        WebView(state, Modifier.fillMaxSize())
                    }
                } else {
                    BasicText("other screen", Modifier.padding(8.dp))
                }
            }
        }
    }

    override fun onDestroy() {
        // The app owns the WebView it supplied: it destroys it when it drops it.
        kept?.destroy()
        kept = null
        super.onDestroy()
    }

    private companion object {
        const val TAG = "WebViewDemo"

        val PAGE =
            """
            <!doctype html>
            <html><head><title>loading</title>
            <meta name="viewport" content="width=device-width">
            <style>body { margin: 0; height: 100vh; font: 18px sans-serif; background: #def; }</style>
            </head>
            <body>tap to count
              <script>
                const id = Math.random().toString(36).slice(2, 8);
                let taps = 0;
                const show = () => { document.title = 'page:' + id + ':' + taps; };
                document.body.addEventListener('click', () => { taps++; show(); });
                show();
              </script>
            </body></html>
            """.trimIndent()
    }
}
