@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.webview
import platform.WebKit.WKWebView
import platform.CoreGraphics.CGRectMake
internal actual fun focusAppleWebView(view: WKWebView) { view.window?.makeFirstResponder(view) }
internal actual fun layoutAppleWebView(view: WKWebView, bounds: WebViewBounds) {
    view.setFrame(CGRectMake(bounds.x.toDouble(), bounds.y.toDouble(), bounds.width.toDouble(), bounds.height.toDouble()))
}
internal actual fun visibleAppleWebView(view: WKWebView, visible: Boolean) { view.setHidden(!visible) }
internal actual fun detachAppleWebView(view: WKWebView) { view.removeFromSuperview() }
