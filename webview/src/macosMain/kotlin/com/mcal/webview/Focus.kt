@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.webview

import kotlinx.cinterop.*
import platform.WebKit.WKWebView
import platform.AppKit.*
import platform.Foundation.NSPoint
import platform.CoreGraphics.*

private class WebContainer : NSView(CGRectMake(0.0,0.0,1.0,1.0)) {
    var focus: ((Boolean)->Unit)? = null
    override fun isFlipped(): Boolean = true
    override fun hitTest(point:CValue<NSPoint>):NSView? = super.hitTest(point).also {
        if(it!=null && it!==this)focus?.invoke(true)
    }
}
private class Placement(val view:WKWebView,val container:WebContainer) {
    var bounds=WebViewBounds(0f,0f,1f,1f);var clip:WebViewBounds?=null;var focused=false
    val observers=LinkedHashSet<(Boolean)->Unit>()
    fun focus(value:Boolean){if(focused!=value){focused=value;observers.toList().forEach{it(value)}}}
    fun layout(){
        val b=bounds;val c=clip;val parent=container.superview
        val x=if(c==null)b.x else maxOf(b.x,c.x);val y=if(c==null)b.y else maxOf(b.y,c.y)
        val r=if(c==null)b.x+b.width else minOf(b.x+b.width,c.x+c.width)
        val z=if(c==null)b.y+b.height else minOf(b.y+b.height,c.y+c.height)
        val h=maxOf(0f,z-y)
        val py=if(parent!=null && !parent.isFlipped())parent.bounds.useContents{size.height}-y-h else y.toDouble()
        container.setFrame(CGRectMake(x.toDouble(),py,maxOf(0f,r-x).toDouble(),h.toDouble()))
        view.setFrame(CGRectMake((b.x-x).toDouble(),(b.y-y).toDouble(),b.width.toDouble(),b.height.toDouble()))
    }
}
@kotlin.native.concurrent.ThreadLocal
private val placements=mutableMapOf<WKWebView,Placement>()
internal actual fun attachAppleWebView(view:WKWebView,owner:COpaquePointer){
    val parent=interpretObjCPointer<NSView>(owner.rawValue);val container=WebContainer()
    container.wantsLayer=true;container.layer?.masksToBounds=true
    val p=Placement(view,container);placements[view]=p;container.focus=p::focus
    container.addSubview(view);parent.addSubview(container)
}
internal actual fun focusAppleWebView(view:WKWebView){view.window?.makeFirstResponder(view);placements[view]?.focus(true)}
internal actual fun clearFocusAppleWebView(view:WKWebView){view.window?.makeFirstResponder(null);placements[view]?.focus(false)}
internal actual fun layoutAppleWebView(view:WKWebView,bounds:WebViewBounds){val p=placements[view];if(p==null)view.setFrame(CGRectMake(bounds.x.toDouble(),bounds.y.toDouble(),bounds.width.toDouble(),bounds.height.toDouble()))else{p.bounds=bounds;p.layout()}}
internal actual fun clipAppleWebView(view:WKWebView,bounds:WebViewBounds?){placements[view]?.let{it.clip=bounds;it.layout()}}
internal actual fun visibleAppleWebView(view:WKWebView,visible:Boolean){(placements[view]?.container ?: view).setHidden(!visible)}
internal actual fun observeAppleWebViewFocus(view:WKWebView,callback:(Boolean)->Unit):AutoCloseable{
    val p=placements[view] ?: throw IllegalStateException("Focus observation requires a window-owned Apple WebView")
    p.observers.add(callback);return AutoCloseable{p.observers.remove(callback);Unit}
}
internal actual fun detachAppleWebView(view:WKWebView){placements.remove(view)?.let{it.container.focus=null;it.observers.clear();it.container.removeFromSuperview()};view.removeFromSuperview()}
