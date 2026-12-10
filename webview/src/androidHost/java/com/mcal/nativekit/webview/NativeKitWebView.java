package com.mcal.nativekit.webview;

import android.app.Activity;
import android.graphics.Bitmap;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import java.util.HashSet;

/** SDK JNI implementation; never instantiated or implemented by application code. */
public final class NativeKitWebView {
    private long owner;
    private final WebView view;
    private final FrameLayout container;
    private double x,y,width=1,height=1,cx,cy,cw,ch;
    private boolean clipped;
    private final HashSet<Long> scripts = new HashSet<>();
    private String failure;
    private int failureCode;
    private boolean loading;
    private final boolean javascript;
    private static native int navigation(long owner, String url, boolean main, boolean gesture);
    private static native void event(long owner, int type, long token, String text, String detail, double progress, int flags, int error);

    public static NativeKitWebView create(Activity activity, long owner, boolean javascript, String userAgent) {
        return new NativeKitWebView(activity, owner, javascript, userAgent);
    }
    private NativeKitWebView(Activity activity, long owner, boolean javascript, String userAgent) {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("WebView needs Android main looper");
        this.owner = owner; this.javascript = javascript;
        view = new WebView(activity);
        container = new FrameLayout(activity);
        container.setClipChildren(true); container.setClipToPadding(true);
        container.addView(view, new FrameLayout.LayoutParams(1,1));
        view.setOnFocusChangeListener((value, focused) -> {
            if (this.owner != 0) event(this.owner,4,0,null,null,0,focused?1:0,0);
        });
        view.getSettings().setJavaScriptEnabled(javascript);
        view.getSettings().setAllowFileAccess(false);
        view.getSettings().setAllowContentAccess(false);
        if (userAgent != null) view.getSettings().setUserAgentString(userAgent);
        container.setVisibility(View.GONE);
        view.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView value, WebResourceRequest request) {
                return NativeKitWebView.this.owner == 0 || navigation(NativeKitWebView.this.owner,
                    request.getUrl().toString(), request.isForMainFrame(), request.hasGesture()) != 0;
            }
            @Override public boolean shouldOverrideUrlLoading(WebView value, String url) {
                return NativeKitWebView.this.owner == 0 || navigation(NativeKitWebView.this.owner, url, true, false) != 0;
            }
            @Override public void onPageStarted(WebView value, String url, Bitmap icon) {
                if (NativeKitWebView.this.owner == 0) return;
                scripts.clear(); failure = null; failureCode = 0; loading = true;
                event(NativeKitWebView.this.owner, 3, 0, null, null, 0, 0, 0); state();
            }
            @Override public void onPageFinished(WebView value, String url) { loading = false; state(); }
            @Override public void onReceivedError(WebView value, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) {
                    loading = false; failure = error.getDescription().toString(); failureCode = error.getErrorCode(); state();
                }
            }
        });
        view.setWebChromeClient(new WebChromeClient() {
            @Override public void onProgressChanged(WebView value, int progress) { state(); }
            @Override public void onReceivedTitle(WebView value, String title) { state(); }
        });
        try { activity.addContentView(container, new FrameLayout.LayoutParams(1,1)); }
        catch (RuntimeException error) { view.destroy(); throw error; }
    }
    private void state() {
        if (owner == 0) return;
        int flags = (loading ? 1 : 0) | (view.canGoBack() ? 2 : 0) | (view.canGoForward() ? 4 : 0);
        event(owner, 1, 0, view.getUrl(), failure != null ? failure : view.getTitle(), view.getProgress()/100.0, flags, failureCode);
    }
    public void loadUrl(String url) {
        if (owner != 0 && navigation(owner, url, true, false) == 0 && owner != 0) view.loadUrl(url);
    }
    public void loadHtml(String html, String base) { view.loadDataWithBaseURL(base, html, "text/html", "UTF-8", null); }
    public void stop() { scripts.clear(); view.stopLoading(); loading = false; state(); }
    public void reload() { view.reload(); }
    public boolean back() { if (!view.canGoBack()) return false; view.goBack(); return true; }
    public boolean forward() { if (!view.canGoForward()) return false; view.goForward(); return true; }
    public void bounds(double x, double y, double width, double height) {
        this.x=x;this.y=y;this.width=width;this.height=height;layout();
    }
    public void clip(double x,double y,double width,double height,boolean enabled) {
        cx=x;cy=y;cw=width;ch=height;clipped=enabled;layout();
    }
    private void layout() {
        double left=clipped?Math.max(x,cx):x,top=clipped?Math.max(y,cy):y;
        double right=clipped?Math.min(x+width,cx+cw):x+width,bottom=clipped?Math.min(y+height,cy+ch):y+height;
        FrameLayout.LayoutParams outer = new FrameLayout.LayoutParams(Math.max(0,(int)Math.round(right-left)),Math.max(0,(int)Math.round(bottom-top)));
        outer.leftMargin=(int)Math.round(left);outer.topMargin=(int)Math.round(top);container.setLayoutParams(outer);
        FrameLayout.LayoutParams inner = new FrameLayout.LayoutParams(Math.max(0,(int)Math.round(width)),Math.max(0,(int)Math.round(height)));
        inner.leftMargin=(int)Math.round(x-left);inner.topMargin=(int)Math.round(y-top);view.setLayoutParams(inner);
    }
    public void visible(boolean visible) { container.setVisibility(visible ? View.VISIBLE : View.GONE); }
    public void focus() { view.requestFocus(); }
    public void clearFocus() { view.clearFocus(); }
    public void evaluate(long token, String script) {
        if (!javascript) { event(owner,2,token,null,"JavaScript is disabled",0,0,-1); return; }
        scripts.add(token);
        // Wrap results so Android's undefined/null conflation does not leak into the common contract.
        String expression = "(function(){const value=(0,eval)(" + org.json.JSONObject.quote(script)
            + ");if(value===undefined)return {undefined:true};return {json:JSON.stringify(value)};})()";
        view.evaluateJavascript(expression, result -> {
            if (owner == 0 || !scripts.remove(token)) return;
            try {
                org.json.JSONObject envelope = new org.json.JSONObject(result);
                String json = envelope.optBoolean("undefined") ? null : envelope.getString("json");
                event(owner,2,token,json,null,0,0,0);
            } catch (Exception error) { event(owner,2,token,null,"JavaScript failed or returned a non-JSON result",0,0,-1); }
        });
    }
    public void cancel(long token) { scripts.remove(token); }
    public void close() {
        if (owner == 0) return;
        owner = 0; scripts.clear();
        view.stopLoading(); view.setWebChromeClient(null); view.setWebViewClient(null); view.setOnFocusChangeListener(null);
        if (container.getParent() instanceof ViewGroup) ((ViewGroup)container.getParent()).removeView(container);
        container.removeView(view);
        view.destroy();
    }
}
