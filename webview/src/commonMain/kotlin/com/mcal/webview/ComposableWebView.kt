@file:OptIn(com.mcal.ui.InternalUiApi::class)
@file:Suppress("FunctionName")
package com.mcal.webview

import com.mcal.ui.Modifier
import com.mcal.ui.runtime.Composable
import com.mcal.ui.runtime.internal.CompositionBridge

/**
 * Places [view] in the SDK window. This declaration owns the view until it leaves composition;
 * native callbacks detach immediately and finalization is joined by the SDK scene/owner.
 */
@Composable
public fun WebView(view: WebView, modifier: Modifier = Modifier): Unit =
    CompositionBridge.currentScope().WebView("webview", view, modifier)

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
): Unit = CompositionBridge.currentScope().WebView(
    key = "webview",
    owner = owner,
    modifier = modifier,
    options = options,
    navigation = navigation,
    openExternal = openExternal,
    view = view,
)
