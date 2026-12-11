@file:OptIn(com.mcal.webview.WebViewHostApi::class)
package com.mcal.platform

import com.mcal.webview.*
import kotlinx.coroutines.CoroutineDispatcher

/** Host callbacks are serialized by the window's UI dispatcher. */
internal class PlatformWebViewHost(
    override val kind: WebViewHostKind,
    override val handle: Long,
    override val displayHandle: Long = 0,
    override val elementId: String? = null,
    override val helperLibraryPath: String? = null,
    override val dispatcher: CoroutineDispatcher,
    private val scale: () -> Float = { 1f },
    private val checkThread: () -> Unit,
) : WebViewHost {
    private val disposal = linkedSetOf<() -> Unit>()
    private val pumps = linkedSetOf<() -> Unit>()
    private var closed = false
    private var disposing = false
    override val density: Float get() = scale().takeIf { it.isFinite() && it > 0f } ?: 1f
    override fun checkUiThread() { checkThread(); check(!closed) { "Window is closed" } }
    override fun onDispose(callback: () -> Unit): AutoCloseable {
        checkUiThread(); check(!disposing) { "Window is closing" }; disposal.add(callback)
        return AutoCloseable { checkThread(); disposal.remove(callback) }
    }
    override fun onPump(callback: () -> Unit): AutoCloseable {
        checkUiThread(); check(!disposing) { "Window is closing" }; pumps.add(callback)
        return AutoCloseable { checkThread(); pumps.remove(callback) }
    }
    fun pump() {
        checkThread()
        for (callback in pumps.toList()) if (!closed && callback in pumps) callback()
    }
    fun dispose() {
        checkThread(); if (closed || disposing) return
        disposing = true
        // Registrations may remove themselves while their callbacks run.
        var failure: Throwable? = null
        for (callback in disposal.toList()) try { callback() } catch (error: Throwable) {
            if (failure == null) failure = error else failure.addSuppressed(error)
        }
        disposal.clear(); pumps.clear(); closed = true; disposing = false
        failure?.let { throw it }
    }
}
