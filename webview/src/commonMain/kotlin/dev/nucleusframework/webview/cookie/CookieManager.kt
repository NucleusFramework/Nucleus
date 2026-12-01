package dev.nucleusframework.webview.cookie

/**
 * Cookie Manager exposing access to cookies of the WebView.
 *
 * Platform implementations are backed by the underlying WebView.
 */
public interface CookieManager {
    /** Stores [cookie] for [url]. On wasmJs, [url] is ignored and the cookie goes to `document.cookie`. */
    public suspend fun setCookie(
        url: String,
        cookie: Cookie,
    )

    /**
     * Returns the cookies stored for [url]. On wasmJs, [url] is ignored and only the name and value
     * of the page's own cookies are returned.
     */
    public suspend fun getCookies(url: String): List<Cookie>

    /** Deletes every cookie stored by the WebView. */
    public suspend fun removeAllCookies()

    /** Deletes the cookies stored for [url]. On wasmJs, it deletes every cookie the page can see. */
    public suspend fun removeCookies(url: String)
}

/**
 * Creates the platform's [CookieManager]. Prefer [dev.nucleusframework.webview.web.WebViewState.cookieManager]:
 * on desktop a manager only acts once attached to the WebView showing its state, so one created here
 * on its own does nothing.
 */
@Suppress("FunctionName") // Builder Function
public expect fun WebViewCookieManager(): CookieManager
