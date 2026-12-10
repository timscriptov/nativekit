@file:OptIn(WebViewHostApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.webview

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlin.test.*

class WebViewOwnerTest {
    @Test fun unavailableOwnerFailsExplicitlyWithoutAllocatingNativeResources() {
        val owner = WebViewOwner.unavailable()
        assertFalse(owner.available)
        assertFailsWith<WebViewUnsupportedException> { owner.create() }
        owner.close()
        assertFailsWith<IllegalStateException> { owner.create() }
    }

    @Test fun hostDisposalClosesEveryViewAndUserCloseIsIdempotent() = runTest {
        val host = FakeHost(StandardTestDispatcher(testScheduler))
        val created = ArrayList<FakeWebView>()
        val owner = WebViewOwner(host) { _, _, _, _ -> FakeWebView().also(created::add) }
        val first = owner.create(); owner.create()
        first.close(); first.close()
        host.dispose()
        owner.closeAndJoin()
        assertEquals(listOf(1,1), created.map { it.closes })
        assertTrue(created.all { it.joined })
        assertEquals(0, host.disposalCallbacks.size)
        assertFailsWith<IllegalStateException> { owner.create() }
    }

    @Test fun inheritedOwnerWorksForCurrentAndSuppliedCoroutineScopes() = runTest {
        val host = FakeHost(StandardTestDispatcher(testScheduler))
        var count = 0
        val owner = WebViewOwner(host) { _, _, _, _ -> count++; FakeWebView() }
        CoroutineScope(coroutineContext + owner).createWebView()
        withContext(owner) { createWebView() }
        assertEquals(2, count)
        owner.closeAndJoin()
        assertFailsWith<WebViewUnsupportedException> { CoroutineScope(coroutineContext).createWebView() }
    }

    @Test fun removedViewStartsFinalizationImmediatelyAndOwnerWaitsForIt() = runTest {
        val host = FakeHost(StandardTestDispatcher(testScheduler))
        val gate = CompletableDeferred<Unit>()
        val backend = FakeWebView(gate)
        val owner = WebViewOwner(host) { _, _, _, _ -> backend }
        val view = owner.create()
        view.close()
        assertTrue(backend.joinStarted)
        val joined = async { owner.closeAndJoin() }
        runCurrent()
        assertFalse(joined.isCompleted)
        gate.complete(Unit)
        joined.await()
        assertTrue(backend.joined)
    }

    @Test fun oneBackendCloseFailureDoesNotLeakSiblingViews() = runTest {
        val host = FakeHost(StandardTestDispatcher(testScheduler))
        val broken = FakeWebView(closeFailure = true)
        val other = FakeWebView()
        val queue = ArrayDeque(listOf(broken, other))
        val owner = WebViewOwner(host) { _, _, _, _ -> queue.removeFirst() }
        owner.create(); owner.create()
        assertFailsWith<IllegalStateException> { owner.close() }
        assertEquals(1, other.closes)
        owner.closeAndJoin()
    }
}

@OptIn(WebViewHostApi::class)
internal class FakeHost(override val dispatcher: CoroutineDispatcher) : WebViewHost {
    override val kind = WebViewHostKind.BrowserElement
    override val handle = 0L
    private var disposed = false
    val disposalCallbacks = LinkedHashSet<() -> Unit>()
    override fun checkUiThread() { check(!disposed) { "Host is disposed" } }
    override fun onDispose(callback: () -> Unit): AutoCloseable {
        disposalCallbacks.add(callback); return AutoCloseable { disposalCallbacks.remove(callback); Unit }
    }
    override fun onPump(callback: () -> Unit): AutoCloseable = AutoCloseable {}
    fun dispose() { disposalCallbacks.toList().forEach { it() }; disposed = true }
}

internal class FakeWebView(private val gate: CompletableDeferred<Unit>? = null, private val closeFailure: Boolean = false) : WebView {
    override val state = MutableStateFlow(WebViewState())
    override val capabilities = WebViewCapabilities(true,true,true,true)
    var closes = 0; var joinStarted = false; var joined = false
    var lastBounds: WebViewBounds? = null; var lastClip: WebViewBounds? = null; var visibleValue = false
    var focusRequests = 0; var focusClears = 0
    private val focus = LinkedHashSet<(Boolean) -> Unit>()
    override fun loadUrl(url: String) { checkUrl(url) }
    override fun loadHtml(html: String, baseUrl: String?) {}
    override fun stop() {}
    override fun reload() {}
    override fun goBack() = false
    override fun goForward() = false
    override fun setBounds(bounds: WebViewBounds) { lastBounds = bounds }
    override fun setClip(bounds: WebViewBounds?) { lastClip = bounds }
    override fun setVisible(visible: Boolean) { visibleValue = visible }
    override fun requestFocus() { focusRequests++; signalFocus(true) }
    override fun clearFocus() { focusClears++; signalFocus(false) }
    override fun observeFocus(callback: (Boolean) -> Unit): AutoCloseable { focus.add(callback); return AutoCloseable { focus.remove(callback); Unit } }
    fun signalFocus(focused: Boolean) { focus.toList().forEach { it(focused) } }
    override suspend fun evaluateJavaScript(script: String): String? = "null"
    override fun close() { closes++; if (closeFailure && closes == 1) error("Close failed") }
    override suspend fun closeAndJoin() { joinStarted = true; gate?.await(); joined = true }
}
