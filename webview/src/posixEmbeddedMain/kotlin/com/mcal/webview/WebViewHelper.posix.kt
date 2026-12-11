@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, WebViewHostApi::class)
package com.mcal.webview

import kotlinx.cinterop.*
import platform.posix.*

private class PosixWebViewHelper(private val handle: COpaquePointer) : WebViewHelperHandle {
    override fun symbol(name: String): COpaquePointer? = dlsym(handle, name)
    override fun discard() { check(dlclose(handle) == 0) { "Cannot unload an unused WebView helper" } }
}
private val helpers = PinnedWebViewHelpers { name ->
    dlopen(name, RTLD_NOW or RTLD_LOCAL)?.let(::PosixWebViewHelper)
}
internal actual fun loadWebViewHelper(path: String?, requireGtk: Boolean): WebViewNativeHelper =
    helpers.load(path, "libnativekit_webview.so", requireGtk)
