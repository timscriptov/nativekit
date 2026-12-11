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
    private val focusObservers = LinkedHashSet<(Boolean) -> Unit>()
    private var nextScript = 0L
    private val pending = mutableMapOf<Long, kotlinx.coroutines.CancellableContinuation<String?>>()

    init {
        require(!options.privateBrowsing && options.userAgent == null) {
            "The browser does not permit an iframe-specific private session or user agent"
        }
        frame = createFrame(mountId, options.javaScriptEnabled, ::loaded, ::failed) { focused ->
            if (!closed) focusObservers.toList().forEach { it(focused) }
        }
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
        cancelScripts()
        mutable.value = WebViewState(url = url, loading = true)
        frame.loadUrl(url, ++loadSequence)
    }
    override fun loadHtml(html: String, baseUrl: String?) {
        alive(); checkWebText(html)
        baseUrl?.let(::checkUrl)
        cancelScripts()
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
    override fun stop() { alive(); cancelScripts(); frame.stop(); mutable.value = mutable.value.copy(loading = false) }
    override fun reload() { alive(); cancelScripts(); frame.reload(++loadSequence); mutable.value = mutable.value.copy(loading = true, progress = 0f, error = null) }
    override fun goBack(): Boolean { alive(); return false }
    override fun goForward(): Boolean { alive(); return false }
    override fun setBounds(bounds: WebViewBounds) { alive(); frame.bounds(bounds.x, bounds.y, bounds.width, bounds.height) }
    override fun setClip(bounds: WebViewBounds?) { alive(); frame.clip(bounds?.x ?: 0f, bounds?.y ?: 0f, bounds?.width ?: 0f, bounds?.height ?: 0f, bounds != null) }
    override fun clearFocus() { alive(); frame.blur() }
    override fun observeFocus(callback: (Boolean) -> Unit): AutoCloseable {
        alive(); focusObservers.add(callback); return AutoCloseable { focusObservers.remove(callback); Unit }
    }
    override fun setVisible(visible: Boolean) { alive(); frame.visible(visible) }
    override fun requestFocus() { alive(); frame.focus() }
    override suspend fun evaluateJavaScript(script: String): String? {
        alive(); checkWebText(script)
        check(capabilities.evaluateScripts) { "JavaScript is disabled" }
        return suspendCancellableCoroutine { continuation ->
            check(nextScript < 9_007_199_254_740_991L)
            val id = ++nextScript
            pending[id] = continuation
            continuation.invokeOnCancellation { if (!closed && pending.remove(id) != null) frame.cancel(id.toDouble()) }
            if (!continuation.isActive) return@suspendCancellableCoroutine
            frame.evaluate(id.toDouble(), script) { result, error ->
                pending.remove(id)?.let { waiting ->
                    if (error != null) waiting.resumeWithException(WebViewException(-1, error))
                    else waiting.resume(result)
                }
            }
        }
    }
    private fun cancelScripts() {
        val waiting = pending.toMap(); pending.clear()
        waiting.forEach { (id, continuation) -> frame.cancel(id.toDouble()); continuation.cancel() }
    }
    override fun close() {
        if (closed) return
        closed = true
        cancelScripts()
        focusObservers.clear()
        frame.close()
        mutable.value = mutable.value.copy(loading = false, closed = true)
    }
}

private external interface BrowserFrame : JsAny {
    fun loadUrl(url: String, sequence: Int)
    fun loadHtml(html: String, base: String?, sequence: Int)
    fun reload(sequence: Int)
    fun stop()
    fun bounds(x: Float, y: Float, width: Float, height: Float)
    fun clip(x: Float, y: Float, width: Float, height: Float, enabled: Boolean)
    fun blur()
    fun cancel(token: Double)
    fun visible(value: Boolean)
    fun focus()
    fun evaluate(token: Double, script: String, callback: (String?, String?) -> Unit)
    fun close()
}

private fun createFrame(
    mountId: String,
    scripts: Boolean,
    loaded: (Int, String?, String) -> Unit,
    failed: (Int, String) -> Unit,
    focused: (Boolean) -> Unit,
): BrowserFrame = js("""{
    const mount = document.getElementById(mountId);
    if (!mount) throw new Error('WebView mount element was not found');
    let frame = null, closed = false, source = null;
    let onLoaded=loaded,onFailed=failed,onFocus=focused;
    loaded=null;failed=null;focused=null;
    const scriptsPending=new Map();
    let rect={x:0,y:0,w:0,h:0},clip=null;
    function applyClip(){
        if(!frame)return;
        if(!clip){frame.style.clipPath='none';return;}
        const left=Math.max(0,clip.x-rect.x),top=Math.max(0,clip.y-rect.y);
        const right=Math.max(0,rect.x+rect.w-clip.x-clip.w),bottom=Math.max(0,rect.y+rect.h-clip.y-clip.h);
        frame.style.clipPath='inset('+top+'px '+right+'px '+bottom+'px '+left+'px)';
    }
    const parentBlur=()=>{if(!closed&&frame&&document.activeElement===frame&&onFocus)onFocus(true);};
    const parentFocus=()=>{if(!closed&&onFocus)onFocus(false);};
    window.addEventListener('blur',parentBlur);window.addEventListener('focus',parentFocus);
    let style = {position:'absolute',border:'0',display:'none'}, visible = false;
    function replace(next, value) {
        const previous = frame;
        frame = null;
        if (previous) previous.remove();
        source = value;
        const current = document.createElement('iframe');
        current.setAttribute('title', 'Web content');
        const origin = value.url ? ' allow-same-origin' : '';
        current.setAttribute('sandbox', (scripts ? 'allow-scripts allow-forms' : 'allow-forms') + origin);
        Object.assign(current.style, style);
        current.style.display = visible ? 'block' : 'none';
        current.addEventListener('load', () => {
            if (closed || frame !== current) return;
            let title = '', url = null;
            try { title = current.contentDocument?.title || ''; url = current.contentWindow.location.href; } catch (_) {}
            if(onLoaded)onLoaded(next, url, title);
        });
        current.addEventListener('error', () => {
            if (!closed && frame === current) onFailed&&onFailed(next, 'The browser could not load this document');
        });
        if (value.url) current.src = value.url;
        else if (value.base) {
            const parsed = new DOMParser().parseFromString(value.html, 'text/html');
            const tag = parsed.createElement('base'); tag.href = value.base; parsed.head.prepend(tag);
            current.srcdoc = '<!doctype html>' + parsed.documentElement.outerHTML;
        } else current.srcdoc = value.html;
        frame = current;
        mount.appendChild(current);applyClip();
    }
    return {
        loadUrl(url, next) { replace(next, {url}); },
        loadHtml(html, base, next) { replace(next, {html, base}); },
        reload(next) { if (source) replace(next, source); },
        stop() { const previous=frame; frame=null; if(previous)previous.remove(); },
        bounds(x,y,w,h) {
            rect={x,y,w,h};
            Object.assign(style,{left:x+'px',top:y+'px',width:w+'px',height:h+'px'});
            if (frame) Object.assign(frame.style,style);applyClip();
        },
        visible(value) { visible=value; style.display=value?'block':'none'; if(frame)frame.style.display=style.display; },
        clip(x,y,w,h,enabled){clip=enabled?{x,y,w,h}:null;applyClip();},
        focus() { if(frame){frame.focus();if(onFocus)onFocus(true);} },
        blur() { if(frame)frame.blur();if(onFocus)onFocus(false); },
        cancel(token){scriptsPending.delete(token);},
        evaluate(token,script,callback) {
            const current=frame;
            scriptsPending.set(token,callback);callback=null;
            function complete(value,error){
                const waiting=scriptsPending.get(token);scriptsPending.delete(token);
                if(waiting&&!closed&&frame===current)waiting(value,error);
            }
            try {
                if (!current) throw new Error('WebView has no active document');
                const result = current.contentWindow.eval(script);
                Promise.resolve(result).then(value => {
                    try {
                        const json=value===undefined?null:JSON.stringify(value);
                        if(value!==undefined&&json===undefined)throw new Error('JavaScript result is not JSON serializable');
                        complete(json,null);
                    } catch(error){complete(null,String(error));}
                },error=>complete(null,String(error)));
            } catch(error) {complete(null,String(error));}
        },
        close() {
            closed=true;onLoaded=null;onFailed=null;onFocus=null;scriptsPending.clear();
            window.removeEventListener('blur',parentBlur);window.removeEventListener('focus',parentFocus);
            const previous=frame;frame=null;source=null;if(previous)previous.remove();
        }
    };
}""")

@OptIn(WebViewHostApi::class)
internal actual fun createPlatformWebView(
    host: WebViewHost, options: WebViewOptions,
    navigation: (NavigationRequest) -> NavigationDecision, openExternal: (String) -> Unit,
): WebView {
    host.checkUiThread()
    require(host.kind == WebViewHostKind.BrowserElement)
    return BrowserWebView(requireNotNull(host.elementId), options, navigation, openExternal)
}
