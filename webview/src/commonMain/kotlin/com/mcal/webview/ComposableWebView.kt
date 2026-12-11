@file:Suppress("FunctionName")
package com.mcal.webview

import com.mcal.ui.Modifier
import com.mcal.ui.NativeSurface
import com.mcal.ui.runtime.Composable
import com.mcal.ui.runtime.remember

/**
 * Places [view] in the SDK window. This declaration owns the view until it leaves composition;
 * native callbacks detach immediately and finalization is joined by the SDK scene/owner.
 */
@Composable
public fun WebView(view: WebView, modifier: Modifier = Modifier) {
    val surface = remember(Identity(view)) { WebViewSurface(view) }
    NativeSurface(surface, modifier)
}

/**
 * Creates and retains one view from [owner] at this composition call site. Existing options and
 * navigation callbacks retain their system-engine semantics. [view] receives the current
 * controller during composition; it is an ordinary callback and cannot emit widgets.
 */
@Composable
public fun WebView(
    owner: WebViewOwner,
    modifier: Modifier = Modifier,
    options: WebViewOptions = WebViewOptions(),
    navigation: (NavigationRequest) -> NavigationDecision = { NavigationDecision.Allow },
    openExternal: (String) -> Unit = {},
    view: (WebView) -> Unit = {},
) {
    val slot = remember(Identity(owner), options) {
        CreationSlot().also { state ->
            state.navigation = navigation
            state.openExternal = openExternal
            state.view = owner.create(options, { request -> state.navigation(request) }, { url -> state.openExternal(url) })
        }
    }
    slot.navigation = navigation
    slot.openExternal = openExternal
    val current = requireNotNull(slot.view)
    WebView(current, modifier)
    view(current)
}

private class CreationSlot {
    var view: WebView? = null
    var navigation: (NavigationRequest) -> NavigationDecision = { NavigationDecision.Allow }
    var openExternal: (String) -> Unit = {}
}

private class Identity(private val value: Any) {
    override fun equals(other: Any?): Boolean = other is Identity && other.value === value
    override fun hashCode(): Int = 0
}
