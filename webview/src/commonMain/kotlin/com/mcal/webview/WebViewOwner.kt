package com.mcal.webview

import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlinx.coroutines.*

/** SDK window integration. Application code obtains its owner from ApplicationWindow. */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR)
public annotation class WebViewHostApi

@WebViewHostApi
public enum class WebViewHostKind { AndroidActivity, IOSView, MacOSView, WindowsWindow, LinuxX11Window, LinuxWaylandSurface, LinuxGtkContainer, BrowserElement }

/** Handles remain valid until all onDispose callbacks return. All callbacks run on the UI thread. */
@WebViewHostApi
public interface WebViewHost : CoroutineContext.Element {
    public companion object Key : CoroutineContext.Key<WebViewHost>
    override val key: CoroutineContext.Key<*> get() = Key
    public val kind: WebViewHostKind
    public val handle: Long
    public val displayHandle: Long get() = 0L
    public val elementId: String? get() = null
    /** Optional SDK helper file or directory; otherwise the OS native-library search path is used. */
    public val helperLibraryPath: String? get() = null
    /** Physical pixels per UI logical pixel. Apple and browser views already use logical units. */
    public val density: Float get() = 1f
    public val dispatcher: CoroutineDispatcher
    public fun checkUiThread()
    public fun onDispose(callback: () -> Unit): AutoCloseable
    public fun onPump(callback: () -> Unit): AutoCloseable
}

/** Window-owned system web views. Closing removes every view before releasing the parent window. */
@OptIn(WebViewHostApi::class)
public class WebViewOwner internal constructor(
    private val host: WebViewHost?,
    private val factory: (WebViewHost, WebViewOptions, (NavigationRequest) -> NavigationDecision, (String) -> Unit) -> WebView,
) : AbstractCoroutineContextElement(Key), AutoCloseable {
    public companion object Key : CoroutineContext.Key<WebViewOwner> {
        /** For synthetic/test windows with no native parent. Creating a view fails explicitly. */
        public fun unavailable(): WebViewOwner = WebViewOwner(null, ::createPlatformWebView)
    }
    @WebViewHostApi public constructor(host: WebViewHost) : this(host, ::createPlatformWebView)
    public val available: Boolean get() = host != null
    private var closed = false
    private val views = LinkedHashSet<OwnedWebView>()
    private val finalizerScope = host?.let { CoroutineScope(SupervisorJob() + it.dispatcher) }
    private val finalizers = LinkedHashSet<Job>()
    private var finalizerFailure: Throwable? = null
    private val registration: AutoCloseable?
    init {
        host?.checkUiThread()
        require(host == null || host.density.isFinite() && host.density > 0f)
        registration = host?.onDispose(::close)
    }
    public fun create(
        options: WebViewOptions = WebViewOptions(),
        navigation: (NavigationRequest) -> NavigationDecision = { NavigationDecision.Allow },
        openExternal: (String) -> Unit = {},
    ): WebView {
        host?.checkUiThread()
        check(!closed) { "WebView owner is closed" }
        val view = factory(host ?: throw WebViewUnsupportedException("This window has no system WebView host"), options, navigation, openExternal)
        return OwnedWebView(view).also { views.add(it) }
    }
    override fun close() {
        if (closed) return
        host?.checkUiThread()
        closed = true
        var failure: Throwable? = null
        try { registration?.close() } catch (error: Throwable) { failure = error }
        for (view in views.toList()) try { view.close() } catch (error: Throwable) {
            if (failure == null) failure = error else failure.addSuppressed(error)
        }
        views.clear()
        failure?.let { throw it }
    }
    /** Callbacks detach during close; joined finalizers finish before the SDK parent/library is released. */
    public suspend fun closeAndJoin() {
        try { close() } finally {
            withContext(NonCancellable) {
                while (finalizers.isNotEmpty()) finalizers.toList().joinAll()
                finalizerScope?.cancel()
            }
        }
        finalizerFailure?.let { throw it }
    }

    private inner class OwnedWebView(private val view: WebView) : WebView by view {
        private var disposed = false
        override fun close() {
            if (disposed) return
            host?.checkUiThread()
            disposed = true
            views.remove(this)
            try { view.close() } finally {
                val job = requireNotNull(finalizerScope).launch(start = CoroutineStart.UNDISPATCHED) {
                    try { view.closeAndJoin() } catch (error: Throwable) {
                        if (finalizerFailure == null) finalizerFailure = error
                    }
                }
                finalizers.add(job)
                job.invokeOnCompletion { finalizers.remove(job) }
            }
        }
        override suspend fun closeAndJoin() {
            try { close() } finally { view.closeAndJoin() }
        }
    }
}

@OptIn(WebViewHostApi::class)
internal expect fun createPlatformWebView(
    host: WebViewHost,
    options: WebViewOptions,
    navigation: (NavigationRequest) -> NavigationDecision,
    openExternal: (String) -> Unit,
): WebView

public class WebViewUnsupportedException(message: String) : UnsupportedOperationException(message)

/** Uses the SDK window owner inherited by this scope. */
public fun CoroutineScope.createWebView(
    options: WebViewOptions = WebViewOptions(),
    navigation: (NavigationRequest) -> NavigationDecision = { NavigationDecision.Allow },
    openExternal: (String) -> Unit = {},
): WebView = (coroutineContext[WebViewOwner]
    ?: throw WebViewUnsupportedException("No window WebViewOwner in this scope")).create(options, navigation, openExternal)

/** Uses the SDK window owner inherited by the current coroutine. */
public suspend fun createWebView(
    options: WebViewOptions = WebViewOptions(),
    navigation: (NavigationRequest) -> NavigationDecision = { NavigationDecision.Allow },
    openExternal: (String) -> Unit = {},
): WebView = (currentCoroutineContext()[WebViewOwner]
    ?: throw WebViewUnsupportedException("No window WebViewOwner in this coroutine")).create(options, navigation, openExternal)
