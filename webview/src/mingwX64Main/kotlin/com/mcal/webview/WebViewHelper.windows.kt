@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, WebViewHostApi::class)
package com.mcal.webview

import kotlinx.cinterop.*
import platform.windows.*

private class WindowsWebViewHelper(private val handle: HMODULE) : WebViewHelperHandle {
    override fun symbol(name: String): COpaquePointer? = GetProcAddress(handle, name)?.reinterpret<ByteVar>()
    override fun discard() { check(FreeLibrary(handle) != 0) { "Cannot unload an unused WebView helper" } }
}
private val helpers = PinnedWebViewHelpers { name -> LoadLibraryW(name)?.let(::WindowsWebViewHelper) }
internal actual fun loadWebViewHelper(path: String?, requireGtk: Boolean): WebViewNativeHelper =
    helpers.load(path, "nativekit_webview.dll", requireGtk)
