package com.mcal.webview
import platform.WebKit.WKWebView
internal actual fun focusAppleWebView(view: WKWebView) { view.window?.makeFirstResponder(view) }
