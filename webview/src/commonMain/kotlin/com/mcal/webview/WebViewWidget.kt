package com.mcal.webview

import com.mcal.ui.NativeSurface
import com.mcal.ui.geometry.UiRect

internal class WebViewSurface(private val view: WebView) : NativeSurface {
    private var closed = false
    private var focused = false
    override fun place(bounds: UiRect, clip: UiRect, visible: Boolean, focused: Boolean) {
        if (closed) return
        view.setBounds(WebViewBounds(bounds.x, bounds.y, bounds.width, bounds.height))
        view.setClip(WebViewBounds(clip.x, clip.y, clip.width, clip.height))
        view.setVisible(visible)
        if (focused && !this.focused) view.requestFocus()
        else if (!focused && this.focused) view.clearFocus()
        this.focused = focused
    }
    override fun observeFocus(callback: (Boolean) -> Unit): AutoCloseable = view.observeFocus {
        if (!closed) { focused = it; callback(it) }
    }
    override fun close() { if (!closed) { closed = true; view.close() } }
    override suspend fun closeAndJoin() { try { close() } finally { view.closeAndJoin() } }
}
