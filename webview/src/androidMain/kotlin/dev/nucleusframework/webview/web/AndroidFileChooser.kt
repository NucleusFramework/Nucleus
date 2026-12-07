package dev.nucleusframework.webview.web

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import android.webkit.WebChromeClient.FileChooserParams
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import dev.nucleusframework.webview.util.KLogger

/**
 * Answers a page's `<input type=file>` (#1002): `WebChromeClient.onShowFileChooser` lands in
 * [show], which opens the system picker (`ACTION_GET_CONTENT`) through the composition's
 * Activity Result registry, and the pick (or the cancel) comes back through [onResult].
 *
 * WebView waits for its `ValueCallback` to be called exactly once per request, with `null` on
 * cancel; until then it opens no other chooser for that page. [FileChooserCallbacks] holds
 * that promise.
 */
internal class AndroidFileChooser {
    /** Set while the composition has an Activity Result registry; `null` outside an activity. */
    var launcher: ActivityResultLauncher<Intent>? = null

    private val callbacks = FileChooserCallbacks()

    fun show(
        callback: ValueCallback<Array<Uri>>,
        params: FileChooserParams,
    ): Boolean {
        val launcher = launcher
        if (launcher == null) {
            // Returning false lets WebView cancel the request itself (the page gets `cancel`).
            KLogger.w(tag = TAG) { "<input type=file> ignored: no ActivityResultRegistryOwner above the WebView" }
            return false
        }
        callbacks.begin(callback)
        try {
            launcher.launch(fileChooserIntent(params))
        } catch (e: ActivityNotFoundException) {
            KLogger.e(e, tag = TAG) { "no app handles ACTION_GET_CONTENT" }
            callbacks.complete(null)
        }
        return true
    }

    fun onResult(
        resultCode: Int,
        data: Intent?,
    ) {
        callbacks.complete(selectedUris(resultCode, data))
    }

    /** The WebView is going away: a request still open is answered as a cancel. */
    fun cancel() {
        callbacks.complete(null)
    }

    private companion object {
        const val TAG = "FileChooser"
    }
}

/** Exactly one answer per `onShowFileChooser` request, even when a new one replaces it. */
internal class FileChooserCallbacks {
    private var pending: ValueCallback<Array<Uri>>? = null

    val isPending: Boolean get() = pending != null

    fun begin(callback: ValueCallback<Array<Uri>>) {
        complete(null)
        pending = callback
    }

    fun complete(uris: Array<Uri>?) {
        val callback = pending ?: return
        pending = null
        callback.onReceiveValue(uris)
    }
}

/**
 * Remembers the [AndroidFileChooser] of one WebView, bound to the nearest
 * `ActivityResultRegistryOwner` (a `ComponentActivity`, or one provided through
 * `LocalActivityResultRegistryOwner`). Without one, file inputs are cancelled as before.
 */
@Composable
internal fun rememberAndroidFileChooser(): AndroidFileChooser {
    val chooser = remember { AndroidFileChooser() }
    if (LocalActivityResultRegistryOwner.current != null) {
        val launcher =
            rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                chooser.onResult(result.resultCode, result.data)
            }
        DisposableEffect(launcher) {
            chooser.launcher = launcher
            onDispose { chooser.launcher = null }
        }
    }
    DisposableEffect(chooser) {
        onDispose { chooser.cancel() }
    }
    return chooser
}

/**
 * `ACTION_GET_CONTENT` for [params]: openable documents, filtered on the input's `accept`
 * types when every one of them maps to a MIME type, several at once for `multiple`.
 * `capture` is not honoured: the picker offers the camera only when its provider does.
 */
internal fun fileChooserIntent(params: FileChooserParams): Intent {
    val mimeTypes =
        acceptedMimeTypes(params.acceptTypes.orEmpty().asList()) { extension ->
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        }
    return Intent(Intent.ACTION_GET_CONTENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = mimeTypes.singleOrNull() ?: ANY_MIME_TYPE
        if (mimeTypes.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toTypedArray())
        if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
    }
}

/**
 * The MIME types an `accept` attribute allows, from WebView's `acceptTypes` (one entry per
 * value, or one comma-separated entry on older WebView versions). Extensions (`.pdf`) go through
 * [mimeTypeFromExtension]. An empty result means "anything": the attribute is absent, allows
 * every type, or names an extension with no known MIME type, which a MIME filter would hide.
 */
internal fun acceptedMimeTypes(
    acceptTypes: List<String>,
    mimeTypeFromExtension: (String) -> String?,
): List<String> {
    val tokens =
        acceptTypes
            .flatMap { it.split(',') }
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
    val mimeTypes =
        tokens.map { token ->
            when {
                token.startsWith('.') -> mimeTypeFromExtension(token.substring(1)) ?: return emptyList()
                '/' in token -> token
                else -> return emptyList()
            }
        }
    return if (ANY_MIME_TYPE in mimeTypes) emptyList() else mimeTypes.distinct()
}

/** The documents a picker returned: every `ClipData` item, else `data`; `null` on cancel. */
internal fun selectedUris(
    resultCode: Int,
    data: Intent?,
): Array<Uri>? {
    if (resultCode != Activity.RESULT_OK || data == null) return null
    val clip = data.clipData
    val uris =
        if (clip != null && clip.itemCount > 0) {
            (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        } else {
            listOfNotNull(data.data)
        }
    return uris.takeIf { it.isNotEmpty() }?.toTypedArray()
}

private const val ANY_MIME_TYPE = "*/*"
