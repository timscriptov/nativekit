@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, WebViewHostApi::class)
package com.mcal.webview

import kotlinx.cinterop.*
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

internal interface WebViewHelperHandle {
    fun symbol(name: String): COpaquePointer?
    fun discard()
}
internal expect fun loadWebViewHelper(path: String?, requireGtk: Boolean): WebViewNativeHelper

/** SDK-only dynamic helper. Successful libraries are process-pinned, including after the last view closes. */
@WebViewHostApi
public class WebViewNativeHelper internal constructor(handle: WebViewHelperHandle, requireGtk: Boolean) {
    private val symbols: Map<String, COpaquePointer>
    init {
        fun version(name: String) {
            val address = handle.symbol(name) ?: throw WebViewUnsupportedException("WebView helper is missing $name")
            if (address.reinterpret<CFunction<() -> UInt>>()() != 1u)
                throw WebViewUnsupportedException("Unsupported WebView helper ABI: $name")
        }
        version("nk_webview_abi_version")
        if (requireGtk) version("nk_gtk_host_abi_version")
        val required = webViewHelperSymbols + if (requireGtk) gtkHelperSymbols else emptyList()
        symbols = required.associateWith { name -> handle.symbol(name)
            ?: throw WebViewUnsupportedException("WebView helper is missing $name") }
    }
    /** Only the fixed checked WebView/GTK symbol table is exposed; strings cannot invoke arbitrary exports. */
    public fun symbol(name: String): COpaquePointer = symbols[name]
        ?: throw WebViewUnsupportedException("Unchecked WebView helper export: $name")
    public companion object {
        public fun open(libraryPath: String? = null, requireGtk: Boolean = false): WebViewNativeHelper =
            loadWebViewHelper(libraryPath, requireGtk)
    }
}
internal val webViewHelperSymbols = listOf(
    "nk_webview_abi_version",
    "nk_webview_create",
    "nk_webview_last_error",
    "nk_webview_capabilities",
    "nk_webview_load_url",
    "nk_webview_load_html",
    "nk_webview_stop",
    "nk_webview_reload",
    "nk_webview_back",
    "nk_webview_forward",
    "nk_webview_bounds",
    "nk_webview_clip",
    "nk_webview_clear_focus",
    "nk_webview_visible",
    "nk_webview_focus",
    "nk_webview_evaluate",
    "nk_webview_cancel_script",
    "nk_webview_pump",
    "nk_webview_close",
    "nk_webview_finished",
    "nk_webview_destroy",
)
internal val gtkHelperSymbols = listOf(
    "nk_gtk_host_abi_version",
    "nk_gtk_host_last_error",
    "nk_gtk_host_probe",
    "nk_gtk_host_create",
    "nk_gtk_host_realize",
    "nk_gtk_host_webview_container",
    "nk_gtk_host_overlay_changed",
    "nk_gtk_host_renderer_acquire",
    "nk_gtk_host_renderer_release",
    "nk_gtk_host_size",
    "nk_gtk_host_poll",
    "nk_gtk_host_pump",
    "nk_gtk_host_set_title",
    "nk_gtk_host_set_visible",
    "nk_gtk_host_set_fullscreen",
    "nk_gtk_host_set_cursor",
    "nk_gtk_host_focus_renderer",
    "nk_gtk_host_ime_start",
    "nk_gtk_host_ime_stop",
    "nk_gtk_host_ime_reset",
    "nk_gtk_host_ime_caret",
    "nk_gtk_host_ime_surrounding",
    "nk_gtk_host_clipboard_set",
    "nk_gtk_host_clipboard_request",
    "nk_gtk_host_parent_request",
    "nk_gtk_host_ref",
    "nk_gtk_host_unref",
    "nk_gtk_host_wake",
    "nk_gtk_host_close",
    "nk_gtk_host_finished",
    "nk_gtk_event_clear",
)

/** Only successfully validated libraries are pinned. Failed, unused candidates may be unloaded. */
internal class PinnedWebViewHelpers(private val open: (String) -> WebViewHelperHandle?) {
    private val lock = SynchronizedObject()
    private val handles = LinkedHashMap<String, WebViewHelperHandle>()
    internal val retainedHandles: Int get() = synchronized(lock) { handles.size }
    fun load(path: String?, basename: String, requireGtk: Boolean): WebViewNativeHelper = synchronized(lock) {
        var failure: WebViewUnsupportedException? = null
        for (candidate in webViewHelperCandidates(path, basename)) {
            val pinned = handles[candidate]
            if (pinned != null) {
                try { return@synchronized WebViewNativeHelper(pinned, requireGtk) }
                catch (error: WebViewUnsupportedException) { failure = error; continue }
            }
            if (handles.size >= 8) throw WebViewUnsupportedException("WebView helper exceeds its 8-library process budget")
            val handle = open(candidate) ?: continue
            var accepted = false
            try {
                val checked = WebViewNativeHelper(handle, requireGtk)
                handles[candidate] = handle; accepted = true
                return@synchronized checked
            } catch (error: WebViewUnsupportedException) { failure = error }
            finally { if (!accepted) handle.discard() }
        }
        throw WebViewUnsupportedException(failure?.message ?: "NativeKit WebView helper or its native dependencies are not installed")
    }
}
