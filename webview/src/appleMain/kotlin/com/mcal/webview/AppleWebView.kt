@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.webview

import kotlinx.cinterop.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.CoreGraphics.CGRectMake
import platform.Foundation.*
import platform.darwin.*
import platform.WebKit.*
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Attach nativeView to the owner's UIView/NSView; close before disposing that owner. */
public class AppleWebView(
    options: WebViewOptions = WebViewOptions(),
    private val navigation: (NavigationRequest) -> NavigationDecision = { NavigationDecision.Allow },
    private val openExternal: (String) -> Unit = {},
) : WebView {
    private val mutable = MutableStateFlow(WebViewState())
    override val state: StateFlow<WebViewState> get() = mutable
    override val capabilities = WebViewCapabilities(options.javaScriptEnabled, true, true, true)
    private var closed = false
    private var nextScript = 0L
    private val pending = mutableMapOf<Long, kotlinx.coroutines.CancellableContinuation<String?>>()
    private val scriptCompletions = MutableStateFlow(0)
    private val delegate = Delegate()
    public val nativeView: WKWebView

    init {
        require(NSThread.isMainThread) { "Create WebView on the main UI thread" }
        val configuration = WKWebViewConfiguration()
        configuration.preferences.javaScriptEnabled = options.javaScriptEnabled
        if (options.privateBrowsing) configuration.websiteDataStore = WKWebsiteDataStore.nonPersistentDataStore()
        nativeView = WKWebView(CGRectMake(0.0, 0.0, 1.0, 1.0), configuration)
        nativeView.navigationDelegate = delegate
        options.userAgent?.let { nativeView.customUserAgent = it }
    }

    private fun alive() { check(!closed && NSThread.isMainThread) { "WebView requires a live main-thread owner" } }
    private fun update(error: WebViewError? = null, loading: Boolean = nativeView.loading) {
        if (closed) return
        mutable.value = WebViewState(nativeView.URL?.absoluteString, nativeView.title.orEmpty(), loading,
            nativeView.estimatedProgress.toFloat(), nativeView.canGoBack, nativeView.canGoForward, error)
    }
    override fun loadUrl(url: String) { alive(); checkUrl(url); nativeView.loadRequest(NSURLRequest.requestWithURL(requireNotNull(NSURL.URLWithString(url)))) }
    override fun loadHtml(html: String, baseUrl: String?) { alive(); checkWebText(html); baseUrl?.let(::checkUrl); nativeView.loadHTMLString(html, baseUrl?.let(NSURL::URLWithString)) }
    override fun stop() { alive(); cancelScripts(); nativeView.stopLoading(); update(loading = false) }
    override fun reload() { alive(); nativeView.reload() }
    override fun goBack(): Boolean { alive(); if (!nativeView.canGoBack) return false; nativeView.goBack(); return true }
    override fun goForward(): Boolean { alive(); if (!nativeView.canGoForward) return false; nativeView.goForward(); return true }
    override fun setBounds(bounds: WebViewBounds) { alive(); layoutAppleWebView(nativeView, bounds) }
    override fun setClip(bounds: WebViewBounds?) { alive(); clipAppleWebView(nativeView, bounds) }
    override fun clearFocus() { alive(); clearFocusAppleWebView(nativeView) }
    override fun observeFocus(callback: (Boolean) -> Unit): AutoCloseable { alive(); return observeAppleWebViewFocus(nativeView, callback) }
    override fun setVisible(visible: Boolean) { alive(); visibleAppleWebView(nativeView, visible) }
    override fun requestFocus() { alive(); focusAppleWebView(nativeView) }
    override suspend fun evaluateJavaScript(script: String): String? {
        alive(); checkWebText(script)
        check(capabilities.evaluateScripts) { "JavaScript is disabled" }
        return suspendCancellableCoroutine { continuation ->
            val id = ++nextScript
            val requests = pending
            val completions = scriptCompletions
            requests[id] = continuation
            continuation.invokeOnCancellation { dispatch_async(dispatch_get_main_queue()) { requests.remove(id) } }
            if (!continuation.isActive) { requests.remove(id); return@suspendCancellableCoroutine }
            completions.value++
            nativeView.evaluateJavaScript(script) { result, error ->
                completions.value--
                requests.remove(id)?.let { waiting ->
                    if (error != null) waiting.resumeWithException(WebViewException(error.code.toInt(), error.localizedDescription))
                    else try {
                        val json = if (result == null) null else NSJSONSerialization.dataWithJSONObject(result, NSJSONWritingFragmentsAllowed, null)
                            ?.let { data -> data.bytes?.readBytes(data.length.toInt())?.decodeToString() }
                        if (result != null && json == null) waiting.resumeWithException(WebViewException(-1, "JavaScript result is not JSON serializable"))
                        else waiting.resume(json)
                    } catch (failure: Throwable) { waiting.resumeWithException(failure) }
                }
            }
        }
    }
    private fun cancelScripts() {
        val waiting = pending.values.toList(); pending.clear()
        waiting.forEach { it.cancel() }
    }
    override fun close() {
        if (closed) return
        alive(); closed = true
        nativeView.stopLoading()
        nativeView.navigationDelegate = null
        detachAppleWebView(nativeView)
        cancelScripts()
        mutable.value = mutable.value.copy(loading = false, closed = true)
    }

    override suspend fun closeAndJoin() {
        close()
        withContext(NonCancellable) { scriptCompletions.first { it == 0 } }
    }

    private inner class Delegate : NSObject(), WKNavigationDelegateProtocol {
        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, decidePolicyForNavigationAction: WKNavigationAction, decisionHandler: (WKNavigationActionPolicy) -> Unit) {
            val action = decidePolicyForNavigationAction
            val url = action.request.URL?.absoluteString
            val decision = if (closed || url == null) NavigationDecision.Cancel
                else try {
                    navigation(NavigationRequest(url, action.targetFrame?.mainFrame ?: true, action.navigationType == WKNavigationTypeLinkActivated))
                } catch (_: Throwable) { update(WebViewError(-2, "Navigation policy failed")); NavigationDecision.Cancel }
            decisionHandler(if (decision == NavigationDecision.Allow) WKNavigationActionPolicy.WKNavigationActionPolicyAllow else WKNavigationActionPolicy.WKNavigationActionPolicyCancel)
            if (decision == NavigationDecision.OpenExternally && url != null) try { openExternal(url) } catch (_: Throwable) { update(WebViewError(-2, "External navigation failed")) }
        }
        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didStartProvisionalNavigation: WKNavigation?) { cancelScripts(); update(loading = true) }
        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didFinishNavigation: WKNavigation?) { update(loading = false) }
        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didFailProvisionalNavigation: WKNavigation?, withError: NSError) {
            if (withError.code != NSURLErrorCancelled) update(WebViewError(withError.code.toInt(), withError.localizedDescription), false)
        }
        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didFailNavigation: WKNavigation?, withError: NSError) {
            if (withError.code != NSURLErrorCancelled) update(WebViewError(withError.code.toInt(), withError.localizedDescription), false)
        }
    }
}
internal expect fun focusAppleWebView(view: WKWebView)
internal expect fun layoutAppleWebView(view: WKWebView, bounds: WebViewBounds)
internal expect fun visibleAppleWebView(view: WKWebView, visible: Boolean)
internal expect fun detachAppleWebView(view: WKWebView)

internal expect fun clipAppleWebView(view: WKWebView, bounds: WebViewBounds?)
internal expect fun clearFocusAppleWebView(view: WKWebView)
internal expect fun observeAppleWebViewFocus(view: WKWebView, callback: (Boolean) -> Unit): AutoCloseable
