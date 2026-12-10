@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, WebViewHostApi::class)
package com.mcal.webview

import com.mcal.webview.native.*
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.coroutines.resume
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resumeWithException

internal actual fun createPlatformWebView(
    host: WebViewHost, options: WebViewOptions,
    navigation: (NavigationRequest) -> NavigationDecision, openExternal: (String) -> Unit,
): WebView = NativeWebView(host, options, navigation, openExternal)

private class NativeWebView(
    private val host: WebViewHost, options: WebViewOptions,
    private val navigation: (NavigationRequest) -> NavigationDecision,
    private val openExternal: (String) -> Unit,
) : WebView {
    private val mutable = MutableStateFlow(WebViewState())
    override val state: StateFlow<WebViewState> get() = mutable
    private var closed = false
    private var released = false
    private val focusObservers = LinkedHashSet<(Boolean) -> Unit>()
    private var focused = false
    private var nextScript = 0uL
    private val pending = mutableMapOf<ULong, CancellableContinuation<String?>>()
    private val reference: StableRef<NativeWebView>
    private val native: CPointer<nk_webview>
    private val pump: AutoCloseable
    override val capabilities: WebViewCapabilities
    init {
        host.checkUiThread()
        val kind = when (host.kind) {
            WebViewHostKind.AndroidActivity -> NK_WEBVIEW_ANDROID
            WebViewHostKind.WindowsWindow -> NK_WEBVIEW_WINDOWS
            WebViewHostKind.LinuxX11Window -> NK_WEBVIEW_X11
            WebViewHostKind.LinuxWaylandSurface -> NK_WEBVIEW_WAYLAND
            WebViewHostKind.LinuxGtkContainer -> NK_WEBVIEW_GTK
            else -> error("Invalid native WebView host")
        }
        reference = StableRef.create(this)
        val created = memScoped {
            nk_webview_create(kind, host.handle.toULong(), host.displayHandle.toULong(),
                if (options.javaScriptEnabled) 1 else 0, if (options.privateBrowsing) 1 else 0,
                options.userAgent?.cstr?.ptr, staticCFunction(::nativeNavigation), staticCFunction(::nativeEvent), reference.asCPointer())
        }
        if (created == null) {
            reference.dispose()
            throw WebViewException(-1, nk_webview_last_error()?.toKString() ?: "Cannot create system WebView")
        }
        native = created
        val flags = nk_webview_capabilities(native)
        capabilities = WebViewCapabilities(flags and NK_WEBVIEW_EVALUATE != 0, flags and NK_WEBVIEW_HISTORY != 0,
            flags and NK_WEBVIEW_PRIVATE != 0, flags and NK_WEBVIEW_INTERCEPT != 0, flags and NK_WEBVIEW_MAIN_FRAME != 0)
        try { pump = host.onPump { if (!closed) nk_webview_pump(native) } }
        catch (failure: Throwable) {
            nk_webview_close(native); reference.dispose()
            CoroutineScope(host.dispatcher).launch(start = CoroutineStart.UNDISPATCHED) {
                withContext(NonCancellable) {
                    while (nk_webview_finished(native) == 0) { nk_webview_pump(native); delay(1) }
                    nk_webview_destroy(native)
                }
            }
            throw failure
        }
    }
    private fun alive() { host.checkUiThread(); check(!closed) { "WebView is closed" } }
    override fun loadUrl(url: String) { alive(); checkUrl(url); cancelScripts(); memScoped { nk_webview_load_url(native, url.cstr.ptr) } }
    override fun loadHtml(html: String, baseUrl: String?) { alive(); checkWebText(html); baseUrl?.let(::checkUrl); cancelScripts(); memScoped { nk_webview_load_html(native, html.cstr.ptr, baseUrl?.cstr?.ptr) } }
    override fun stop() { alive(); cancelScripts(); nk_webview_stop(native) }
    override fun reload() { alive(); cancelScripts(); nk_webview_reload(native) }
    override fun goBack(): Boolean { alive(); cancelScripts(); return nk_webview_back(native) != 0 }
    override fun goForward(): Boolean { alive(); cancelScripts(); return nk_webview_forward(native) != 0 }
    override fun setBounds(bounds: WebViewBounds) {
        alive(); val scale = host.density.toDouble()
        nk_webview_bounds(native, bounds.x * scale, bounds.y * scale, bounds.width * scale, bounds.height * scale)
    }
    override fun setClip(bounds: WebViewBounds?) {
        alive(); val scale = host.density.toDouble()
        nk_webview_clip(native, (bounds?.x ?: 0f) * scale, (bounds?.y ?: 0f) * scale,
            (bounds?.width ?: 0f) * scale, (bounds?.height ?: 0f) * scale, if (bounds == null) 0 else 1)
    }
    override fun clearFocus() { alive(); nk_webview_clear_focus(native) }
    override fun observeFocus(callback: (Boolean) -> Unit): AutoCloseable {
        alive(); focusObservers.add(callback)
        return AutoCloseable { if (!closed) host.checkUiThread(); focusObservers.remove(callback); Unit }
    }
    override fun setVisible(visible: Boolean) { alive(); nk_webview_visible(native, if (visible) 1 else 0) }
    override fun requestFocus() { alive(); nk_webview_focus(native) }
    override suspend fun evaluateJavaScript(script: String): String? {
        alive(); checkWebText(script)
        check(capabilities.evaluateScripts) { "JavaScript is disabled" }
        return suspendCancellableCoroutine { continuation ->
            check(nextScript < ULong.MAX_VALUE)
            val token = ++nextScript
            pending[token] = continuation
            continuation.invokeOnCancellation {
                val remove = Runnable { if (!closed && pending.remove(token) != null) nk_webview_cancel_script(native, token) }
                if (host.dispatcher.isDispatchNeeded(EmptyCoroutineContext)) host.dispatcher.dispatch(EmptyCoroutineContext, remove)
                else remove.run()
            }
            if (continuation.isActive) memScoped { nk_webview_evaluate(native, token, script.cstr.ptr) }
        }
    }
    fun navigation(url: String, main: Boolean, gesture: Boolean): Int {
        if (closed) return 1
        return try {
            when (navigation(NavigationRequest(url, main, gesture))) {
                NavigationDecision.Allow -> 0
                NavigationDecision.Cancel -> 1
                NavigationDecision.OpenExternally -> { openExternal(url); 1 }
            }
        } catch (_: Throwable) { mutable.value = mutable.value.copy(error = WebViewError(-2, "Navigation policy failed")); 1 }
    }
    fun event(type: Int, token: ULong, text: String?, detail: String?, progress: Double, flags: Int, error: Int) {
        if (closed) return
        if (type == NK_WEBVIEW_FOCUS) {
            val next = flags != 0
            if (next != focused) { focused = next; focusObservers.toList().forEach { it(next) } }
        } else if (type == NK_WEBVIEW_STATE) {
            mutable.value = WebViewState(text, detail.orEmpty(), flags and NK_WEBVIEW_LOADING != 0,
                progress.toFloat().coerceIn(0f, 1f), flags and NK_WEBVIEW_BACK != 0, flags and NK_WEBVIEW_FORWARD != 0,
                if (error == 0) null else WebViewError(error, detail.orEmpty()))
        } else if (type == NK_WEBVIEW_NAVIGATION_STARTED) cancelScripts()
        else if (type == NK_WEBVIEW_SCRIPT) pending.remove(token)?.let {
            if (it.isActive) {
                if (error == 0) it.resume(text) else it.resumeWithException(WebViewException(error, detail ?: "JavaScript evaluation failed"))
            }
        }
    }
    private fun cancelScripts() {
        val waiting = pending.toMap(); pending.clear()
        waiting.forEach { (token, continuation) -> nk_webview_cancel_script(native, token); continuation.cancel() }
    }
    override fun close() {
        if (closed) return
        host.checkUiThread()
        closed = true
        pump.close()
        focusObservers.clear()
        cancelScripts()
        /* close revokes callbacks on retained OS completion blocks before StableRef disposal. */
        nk_webview_close(native)
        reference.dispose()
        mutable.value = mutable.value.copy(loading = false, closed = true)
    }
    override suspend fun closeAndJoin() {
        close()
        withContext(NonCancellable) {
            while (!released && nk_webview_finished(native) == 0) {
                nk_webview_pump(native)
                delay(1)
            }
            if (!released) { released = true; nk_webview_destroy(native) }
        }
    }
}
private fun nativeNavigation(url: CPointer<ByteVar>?, main: Int, gesture: Int, data: COpaquePointer?): Int =
    try { data?.asStableRef<NativeWebView>()?.get()?.navigation(url?.toKString().orEmpty(), main != 0, gesture != 0) ?: 1 }
    catch (_: Throwable) { 1 }
private fun nativeEvent(type: Int, token: ULong, text: CPointer<ByteVar>?, detail: CPointer<ByteVar>?, progress: Double, flags: Int, error: Int, data: COpaquePointer?) {
    try { data?.asStableRef<NativeWebView>()?.get()?.event(type, token, text?.toKString(), detail?.toKString(), progress, flags, error) }
    catch (_: Throwable) { /* Never unwind through the C ABI. */ }
}
