package com.mcal.webview

import kotlinx.coroutines.flow.StateFlow

public data class WebViewState(
    public val url: String? = null,
    public val title: String = "",
    public val loading: Boolean = false,
    public val progress: Float = 0f,
    public val canGoBack: Boolean = false,
    public val canGoForward: Boolean = false,
    public val error: WebViewError? = null,
    public val closed: Boolean = false,
)
public data class WebViewError(public val code: Int, public val description: String)
public enum class NavigationDecision { Allow, Cancel, OpenExternally }
public data class NavigationRequest(public val url: String, public val mainFrame: Boolean, public val userGesture: Boolean)
public data class WebViewBounds(public val x: Float, public val y: Float, public val width: Float, public val height: Float) {
    init { require(listOf(x, y, width, height).all(Float::isFinite) && width >= 0f && height >= 0f) }
}
public data class WebViewOptions(
    public val javaScriptEnabled: Boolean = true,
    public val privateBrowsing: Boolean = false,
    public val userAgent: String? = null,
)
public data class WebViewCapabilities(
    public val evaluateScripts: Boolean,
    public val navigateHistory: Boolean,
    public val privateBrowsing: Boolean,
    public val interceptNavigation: Boolean,
    /** Whether NavigationRequest.mainFrame is supplied reliably by the system engine. */
    public val navigationMainFrame: Boolean = interceptNavigation,
)

/**
 * A system web surface, owned and called on its platform UI thread.
 * Closing detaches the view, releases native resources and cancels pending script evaluations.
 * A view model may retain URLs/state; it must not retain this platform view across owner disposal.
 */
public interface WebView : AutoCloseable {
    public val state: StateFlow<WebViewState>
    public val capabilities: WebViewCapabilities
    public fun loadUrl(url: String)
    public fun loadHtml(html: String, baseUrl: String? = null)
    public fun stop()
    public fun reload()
    public fun goBack(): Boolean
    public fun goForward(): Boolean
    public fun setBounds(bounds: WebViewBounds)
    /** Clip in the same owner coordinates as setBounds; null restores the full view. */
    public fun setClip(bounds: WebViewBounds?)
    public fun setVisible(visible: Boolean)
    public fun requestFocus()
    public fun clearFocus()
    /** Focus changes are delivered on the UI owner; closing an observation detaches it immediately. */
    public fun observeFocus(callback: (Boolean) -> Unit): AutoCloseable
    /** JSON result; null represents JavaScript undefined. Implementations preserve cancellation. */
    public suspend fun evaluateJavaScript(script: String): String?
    /** Detaches callbacks immediately, then joins backend finalizers. */
    public suspend fun closeAndJoin() { close() }
}

public class WebViewException(public val code: Int, message: String) : IllegalStateException(message)

internal fun checkUrl(url: String) {
    require(url.length in 1..8192 && url.none { it <= '\u001f' || it == '\u007f' }) { "Invalid WebView URL" }
    require(url.startsWith("https://", true) || url.startsWith("http://", true) || url == "about:blank") {
        "WebView loads HTTP(S) documents; use loadHtml for local content"
    }
}

internal fun checkWebText(value: String) {
    require('\u0000' !in value) { "WebView text cannot contain a NUL character" }
}
