@file:OptIn(com.mcal.ui.InternalUiApi::class)

package com.mcal.webview

import com.mcal.ui.Modifier
import com.mcal.ui.InternalUiApi
import com.mcal.ui.NativeSurface
import com.mcal.ui.UiScope
import com.mcal.ui.geometry.UiRect

/** Owns the supplied view until this declaration leaves composition. Use a stable key. */
@Suppress("FunctionName")
@InternalUiApi
public fun UiScope.WebView(key: String, view: WebView, modifier: Modifier = Modifier) {
    val attachment = remember("webview:$key") { AttachmentSlot() }.value
    if (attachment.view !== view) { attachment.view = view; attachment.surface = WebViewSurface(view) }
    NativeSurface(key, modifier, requireNotNull(attachment.surface))
}

/** Creates a window-owned view once; URL, options and callbacks can be controlled through [view]. */
@Suppress("FunctionName")
@InternalUiApi
public fun UiScope.WebView(
    key: String,
    owner: WebViewOwner,
    modifier: Modifier = Modifier,
    options: WebViewOptions = WebViewOptions(),
    navigation: (NavigationRequest) -> NavigationDecision = { NavigationDecision.Allow },
    openExternal: (String) -> Unit = {},
    view: (WebView) -> Unit = {},
) {
    val slot = remember("webview-owner:$key") { CreationSlot() }.value
    if (slot.owner !== owner || slot.options != options) {
        slot.owner = owner; slot.options = options
        slot.view = owner.create(options, { request -> slot.navigation(request) }, { url -> slot.openExternal(url) })
    }
    slot.navigation = navigation; slot.openExternal = openExternal
    val current = requireNotNull(slot.view)
    WebView(key, current, modifier)
    view(current)
}

private class AttachmentSlot { var view: WebView? = null; var surface: WebViewSurface? = null }
private class CreationSlot {
    var owner: WebViewOwner? = null; var options: WebViewOptions? = null; var view: WebView? = null
    var navigation: (NavigationRequest) -> NavigationDecision = { NavigationDecision.Allow }
    var openExternal: (String) -> Unit = {}
}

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
