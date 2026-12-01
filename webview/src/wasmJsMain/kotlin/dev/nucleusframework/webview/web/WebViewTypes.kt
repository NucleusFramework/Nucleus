package dev.nucleusframework.webview.web

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Content types for HTML view
 */
public sealed class HtmlContent {
    /** URL-based content with optional HTTP headers */
    public data class Url(
        val url: String,
        val additionalHttpHeaders: Map<String, String> = emptyMap(),
    ) : HtmlContent()

    /** HTML data content with optional parameters */
    public data class Data(
        val data: String,
        val baseUrl: String? = null,
        val mimeType: String? = null,
        val encoding: String? = "utf-8",
        val historyUrl: String? = null,
    ) : HtmlContent()

    /** POST request content */
    public data class Post(
        private val url: String,
        private val postData: ByteArray,
    ) : HtmlContent() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other == null || this::class != other::class) return false

            other as Post

            if (url != other.url) return false
            if (!postData.contentEquals(other.postData)) return false

            return true
        }

        override fun hashCode(): Int {
            var result = url.hashCode()
            result = 31 * result + postData.contentHashCode()
            return result
        }
    }

    /** Navigation-only content (no rendering) */
    public data object NavigatorOnly : HtmlContent()
}

/**
 * Loading states for HTML view
 */
public sealed class HtmlLoadingState {
    /** Initial state before any loading has started */
    public data object Initializing : HtmlLoadingState()

    /** Content is currently being loaded */
    public data object Loading : HtmlLoadingState()

    /** Loading has finished, with a success or error flag */
    public data class Finished(
        val isError: Boolean = false,
        val errorMessage: String? = null,
    ) : HtmlLoadingState()
}

/**
 * State class for HtmlView component
 */
public class HtmlViewState {
    /** Native HTML element (iframe) */
    public var htmlElement: Any? by mutableStateOf(null)
        internal set

    /** Content to be displayed */
    public var content: HtmlContent by mutableStateOf(HtmlContent.NavigatorOnly)
        internal set

    /** Current loading state */
    public var loadingState: HtmlLoadingState by mutableStateOf(HtmlLoadingState.Initializing)
        internal set

    /** Last URL that was successfully loaded */
    public var lastLoadedUrl: String? by mutableStateOf(null)
        internal set

    /** Title of the current page */
    public var pageTitle: String? by mutableStateOf(null)
        internal set

    /** Error that occurred during loading */
    public var error: Throwable? by mutableStateOf(null)
        internal set
}
