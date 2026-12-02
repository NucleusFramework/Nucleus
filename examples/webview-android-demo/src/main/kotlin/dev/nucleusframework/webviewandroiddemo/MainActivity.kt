package dev.nucleusframework.webviewandroiddemo

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nucleusframework.webview.web.WebView
import dev.nucleusframework.webview.web.rememberWebViewStateWithHTMLData

/**
 * A page with three `<input type=file>` controls, each filling a third of the screen so a
 * script can tap them blindly: one file of any type, several files, and images or PDFs only.
 * Every change event writes `document.title` = `<input>:<count>:<names>`, shown above the page
 * and logged as `TITLE …` under the `WebViewDemo` tag; a tap that never reaches a picker leaves
 * the title at `ready`.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val state = rememberWebViewStateWithHTMLData(PAGE)
            val title = state.pageTitle.orEmpty()
            LaunchedEffect(title) { Log.i(TAG, "TITLE $title") }
            Column(Modifier.fillMaxSize().systemBarsPadding()) {
                BasicText("title: $title", Modifier.padding(8.dp))
                WebView(state, Modifier.fillMaxSize())
            }
        }
    }

    private companion object {
        const val TAG = "WebViewDemo"

        val PAGE =
            """
            <!doctype html>
            <html><head><title>ready</title>
            <meta name="viewport" content="width=device-width">
            <style>
              body { margin: 0; font: 18px sans-serif; }
              label { display: block; height: 30vh; border-bottom: 1px solid #888; padding: 8px; box-sizing: border-box; }
              input { width: 100%; height: 80%; }
            </style></head>
            <body>
              <label>single <input id="single" type="file"></label>
              <label>multiple <input id="multiple" type="file" multiple></label>
              <label>accept image/*,.pdf <input id="accept" type="file" accept="image/*,.pdf"></label>
              <script>
                for (const input of document.querySelectorAll('input')) {
                  input.addEventListener('change', () => {
                    const names = Array.from(input.files).map(f => f.name).join(',');
                    document.title = input.id + ':' + input.files.length + ':' + names;
                  });
                  input.addEventListener('cancel', () => { document.title = input.id + ':cancel'; });
                }
              </script>
            </body></html>
            """.trimIndent()
    }
}
