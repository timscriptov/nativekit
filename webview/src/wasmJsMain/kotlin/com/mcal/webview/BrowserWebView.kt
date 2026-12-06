@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.webview

import kotlin.js.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Embedded browser document. Cross-origin documents obey browser iframe/CSP restrictions.
 * mountId identifies an existing DOM element owned by this application's window.
 */
public class BrowserWebView(
    mountId: String,
    options: WebViewOptions = WebViewOptions(),
    private val navigation: (NavigationRequest) -> NavigationDecision = { NavigationDecision.Allow },
    private val openExternal: (String) -> Unit = {},
) : WebView {
    private val mutable = MutableStateFlow(WebViewState())
    override val state: StateFlow<WebViewState> get() = mutable
    override val capabilities = WebViewCapabilities(options.javaScriptEnabled, false, false, false)
    private var closed = false
    private val frame: BrowserFrame
    private var loadSequence = 0
    private var nextScript = 0L
    private val pending = mutableMapOf<Long, kotlinx.coroutines.CancellableContinuation<String?>>()

    init {
        require(!options.privateBrowsing && options.userAgent == null) {
            "The browser does not permit an iframe-specific private session or user agent"
        }
        frame = createFrame(mountId, options.javaScriptEnabled, ::loaded, ::failed)
    }

    private fun alive() { check(!closed) { "WebView is closed" } }
    private fun allow(url: String): Boolean = when (navigation(NavigationRequest(url, true, false))) {
        NavigationDecision.Allow -> true
        NavigationDecision.Cancel -> false
        NavigationDecision.OpenExternally -> { openExternal(url); false }
    }
    override fun loadUrl(url: String) {
        alive(); checkUrl(url)
        if (!allow(url)) return
        mutable.value = WebViewState(url = url, loading = true)
        frame.loadUrl(url, ++loadSequence)
    }
    override fun loadHtml(html: String, baseUrl: String?) {
        alive()
        baseUrl?.let(::checkUrl)
        mutable.value = WebViewState(url = baseUrl ?: "about:blank", loading = true)
        frame.loadHtml(html, baseUrl, ++loadSequence)
    }
    private fun loaded(sequence: Int, url: String?, title: String) {
        if (!closed && sequence == loadSequence)
            mutable.value = mutable.value.copy(url = url ?: mutable.value.url, title = title, loading = false, progress = 1f)
    }
    private fun failed(sequence: Int, message: String) {
        if (!closed && sequence == loadSequence)
            mutable.value = mutable.value.copy(loading = false, error = WebViewError(-1, message))
    }
    override fun stop() { alive(); frame.stop(); mutable.value = mutable.value.copy(loading = false) }
    override fun reload() { alive(); frame.reload(++loadSequence); mutable.value = mutable.value.copy(loading = true, progress = 0f, error = null) }
    override fun goBack(): Boolean { alive(); return false }
    override fun goForward(): Boolean { alive(); return false }
    override fun setBounds(bounds: WebViewBounds) { alive(); frame.bounds(bounds.x, bounds.y, bounds.width, bounds.height) }
    override fun setVisible(visible: Boolean) { alive(); frame.visible(visible) }
    override fun requestFocus() { alive(); frame.focus() }
    override suspend fun evaluateJavaScript(script: String): String? {
        alive()
        return suspendCancellableCoroutine { continuation ->
            val id = ++nextScript
            pending[id] = continuation
            continuation.invokeOnCancellation { pending.remove(id) }
            frame.evaluate(script) { result, error ->
                pending.remove(id)?.let { waiting ->
                    if (error != null) waiting.resumeWithException(WebViewException(-1, error))
                    else waiting.resume(result)
                }
            }
        }
    }
    override fun close() {
        if (closed) return
        closed = true
        frame.close()
        val waiting = pending.values.toList(); pending.clear()
        waiting.forEach { it.cancel() }
        mutable.value = mutable.value.copy(loading = false, closed = true)
    }
}

private external interface BrowserFrame : JsAny {
    fun loadUrl(url: String, sequence: Int)
    fun loadHtml(html: String, base: String?, sequence: Int)
    fun reload(sequence: Int)
    fun stop()
    fun bounds(x: Float, y: Float, width: Float, height: Float)
    fun visible(value: Boolean)
    fun focus()
    fun evaluate(script: String, callback: (String?, String?) -> Unit)
    fun close()
}

private fun createFrame(
    mountId: String,
    scripts: Boolean,
    loaded: (Int, String?, String) -> Unit,
    failed: (Int, String) -> Unit,
): BrowserFrame = js("""{
    const mount = document.getElementById(mountId);
    if (!mount) throw new Error('WebView mount element was not found');
    let frame = document.createElement('iframe');
    frame.setAttribute('title', 'Web content');
    frame.setAttribute('sandbox', scripts ? 'allow-scripts allow-same-origin allow-forms' : 'allow-same-origin allow-forms');
    frame.style.cssText = 'position:absolute;border:0;display:none';
    let sequence = 0, closed = false;
    function onLoad() {
        if (closed) return;
        let title = '', url = null;
        try { title = frame.contentDocument?.title || ''; url = frame.contentWindow.location.href; } catch (_) {}
        loaded(sequence, url, title);
    }
    function onError() { if (!closed) failed(sequence, 'The browser could not load this document'); }
    frame.addEventListener('load', onLoad);
    frame.addEventListener('error', onError);
    mount.appendChild(frame);
    return {
        loadUrl(url, next) { sequence = next; frame.setAttribute('sandbox', scripts ? 'allow-scripts allow-same-origin allow-forms' : 'allow-same-origin allow-forms'); frame.removeAttribute('srcdoc'); frame.src = url; },
        loadHtml(html, base, next) {
            sequence = next;
            frame.setAttribute('sandbox', scripts ? 'allow-scripts allow-forms' : 'allow-forms');
            if (base) {
                const parsed = new DOMParser().parseFromString(html, 'text/html');
                const tag = parsed.createElement('base'); tag.href = base; parsed.head.prepend(tag);
                frame.srcdoc = '<!doctype html>' + parsed.documentElement.outerHTML;
            } else frame.srcdoc = html;
        },
        reload(next) { sequence = next; try { frame.contentWindow.location.reload(); } catch (_) { frame.src = frame.src; } },
        stop() { try { frame.contentWindow.stop(); } catch (_) {} },
        bounds(x,y,w,h) { Object.assign(frame.style,{left:x+'px',top:y+'px',width:w+'px',height:h+'px'}); },
        visible(value) { frame.style.display = value ? 'block' : 'none'; },
        focus() { frame.focus(); },
        evaluate(script, callback) {
            try {
                const result = frame.contentWindow.eval(script);
                Promise.resolve(result).then(value => {
                    if (!closed) { try { callback(value === undefined ? null : JSON.stringify(value), null); } catch(error) { callback(null, String(error)); } }
                }, error => { if (!closed) callback(null, String(error)); });
            } catch(error) { callback(null, String(error)); }
        },
        close() {
            closed = true;
            frame.removeEventListener('load', onLoad); frame.removeEventListener('error', onError);
            frame.remove(); frame.src = 'about:blank';
        }
    };
}""")
