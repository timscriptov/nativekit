@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, WebViewHostApi::class)
package com.mcal.webview

import kotlinx.cinterop.*
import platform.WebKit.WKWebView

internal actual fun createPlatformWebView(
    host: WebViewHost, options: WebViewOptions,
    navigation: (NavigationRequest) -> NavigationDecision, openExternal: (String) -> Unit,
): WebView {
    host.checkUiThread()
    val owner = requireNotNull(interpretCPointer<COpaque>(host.handle)) { "Missing native web view parent" }
    return AppleWebView(options, navigation, openExternal).also { webView ->
        try { attachAppleWebView(webView.nativeView, owner); webView.setVisible(false) }
        catch (failure: Throwable) { webView.close(); throw failure }
    }
}
internal expect fun attachAppleWebView(view: WKWebView, owner: COpaquePointer)
