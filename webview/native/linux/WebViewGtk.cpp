#include "nativekit_webview.h"
#include "nativekit_gtk_host.h"
#include <gtk/gtk.h>
#include <webkit2/webkit2.h>
#include <memory>
#include <string>
#include <unordered_map>
#include <algorithm>

namespace {
thread_local std::string lastError;
struct State {
    WebKitWebView *view = nullptr;
    GtkFixed *parent = nullptr;
    GtkLayout *container = nullptr;
    double x=0,y=0,width=1,height=1,cx=0,cy=0,cw=0,ch=0;
    bool clipped=false;
    void layout(){
        double left=clipped?std::max(x,cx):x,top=clipped?std::max(y,cy):y;
        double right=clipped?std::min(x+width,cx+cw):x+width,bottom=clipped?std::min(y+height,cy+ch):y+height;
        gtk_fixed_move(parent,GTK_WIDGET(container),int(left),int(top));
        gtk_widget_set_size_request(GTK_WIDGET(container),int(std::max(0.0,right-left)),int(std::max(0.0,bottom-top)));
        GtkAllocation allocation{int(left),int(top),int(std::max(1.0,right-left)),int(std::max(1.0,bottom-top))};
        gtk_widget_size_allocate(GTK_WIDGET(container),&allocation);
        gtk_layout_move(container,GTK_WIDGET(view),int(x-left),int(y-top));
        gtk_widget_set_size_request(GTK_WIDGET(view),int(width),int(height));
        nk_gtk_host_overlay_changed(reinterpret_cast<uintptr_t>(parent));
    }
    nk_webview_navigation navigation = nullptr;
    nk_webview_event event = nullptr;
    void *userdata = nullptr;
    bool closed = false, javascript = true;
    unsigned active=0;
    std::unordered_map<uint64_t, GCancellable *> scripts;
    void emit(int type, uint64_t token = 0, const char *text = nullptr, const char *detail = nullptr, int error = 0) {
        if (closed || !event || !view) return;
        int flags = (webkit_web_view_is_loading(view) ? NK_WEBVIEW_LOADING : 0)
            | (webkit_web_view_can_go_back(view) ? NK_WEBVIEW_BACK : 0)
            | (webkit_web_view_can_go_forward(view) ? NK_WEBVIEW_FORWARD : 0);
        event(type, token, text, detail, webkit_web_view_get_estimated_load_progress(view), flags, error, userdata);
    }
    void state(int error = 0, const char *message = nullptr) {
        if (closed || !view) return;
        emit(NK_WEBVIEW_STATE, 0, webkit_web_view_get_uri(view), message ? message : webkit_web_view_get_title(view), error);
    }
};
using Shared = std::shared_ptr<State>;
Shared get(gpointer pointer) { return *static_cast<Shared *>(pointer); }
void release(gpointer data, GClosure *) { delete static_cast<Shared *>(data); }
void connect(Shared state, const char *signal, GCallback callback) {
    g_signal_connect_data(state->view, signal, callback, new Shared(state), release, GConnectFlags(0));
}
void loading(WebKitWebView *, WebKitLoadEvent phase, gpointer data) {
    auto s = get(data);
    if (s->closed) return;
    if (phase == WEBKIT_LOAD_STARTED) s->emit(NK_WEBVIEW_NAVIGATION_STARTED);
    s->state();
}
gboolean focusIn(GtkWidget *, GdkEventFocus *, gpointer data){auto s=get(data);if(!s->closed&&s->event)s->event(NK_WEBVIEW_FOCUS,0,nullptr,nullptr,0,1,0,s->userdata);return FALSE;}
gboolean focusOut(GtkWidget *, GdkEventFocus *, gpointer data){auto s=get(data);if(!s->closed&&s->event)s->event(NK_WEBVIEW_FOCUS,0,nullptr,nullptr,0,0,0,s->userdata);return FALSE;}
void changed(GObject *, GParamSpec *, gpointer data) { get(data)->state(); }
gboolean failed(WebKitWebView *, WebKitLoadEvent, gchar *, GError *error, gpointer data) {
    auto s = get(data);
    if (!g_error_matches(error, WEBKIT_NETWORK_ERROR, WEBKIT_NETWORK_ERROR_CANCELLED)) s->state(error->code, error->message);
    return FALSE;
}
gboolean policy(WebKitWebView *, WebKitPolicyDecision *decision, WebKitPolicyDecisionType type, gpointer data) {
    auto s = get(data);
    if (s->closed) { webkit_policy_decision_ignore(decision); return TRUE; }
    if (type != WEBKIT_POLICY_DECISION_TYPE_NAVIGATION_ACTION && type != WEBKIT_POLICY_DECISION_TYPE_NEW_WINDOW_ACTION) return FALSE;
    auto action = webkit_navigation_policy_decision_get_navigation_action(WEBKIT_NAVIGATION_POLICY_DECISION(decision));
    const char *url = webkit_uri_request_get_uri(webkit_navigation_action_get_request(action));
    // WebKitGTK exposes navigation actions, but no reliable main-frame property in this API.
    int cancel = s->navigation ? s->navigation(url ? url : "", 1, webkit_navigation_action_is_user_gesture(action), s->userdata) : 0;
    if (cancel || s->closed || type == WEBKIT_POLICY_DECISION_TYPE_NEW_WINDOW_ACTION) webkit_policy_decision_ignore(decision);
    else webkit_policy_decision_use(decision);
    return TRUE;
}
struct Script { Shared state; uint64_t token; };
void evaluated(GObject *source, GAsyncResult *result, gpointer data) {
    std::unique_ptr<Script> call(static_cast<Script *>(data));
    auto s = call->state;
    --s->active;
    GError *error = nullptr;
    JSCValue *value = webkit_web_view_evaluate_javascript_finish(WEBKIT_WEB_VIEW(source), result, &error);
    auto found = s->scripts.find(call->token);
    bool waiting = found != s->scripts.end();
    if (waiting) { g_object_unref(found->second); s->scripts.erase(found); }
    if (waiting && !s->closed) {
        if (error) s->emit(NK_WEBVIEW_SCRIPT, call->token, nullptr, error->message, error->code ? error->code : -1);
        else {
            char *json = value && !jsc_value_is_undefined(value) ? jsc_value_to_json(value, 0) : nullptr;
            if (value && !jsc_value_is_undefined(value) && !json) s->emit(NK_WEBVIEW_SCRIPT, call->token, nullptr, "Result is not JSON serializable", -1);
            else s->emit(NK_WEBVIEW_SCRIPT, call->token, json);
            g_free(json);
        }
    }
    if (value) g_object_unref(value);
    if (error) g_error_free(error);
}
}
struct nk_webview { Shared state; };
extern "C" {
uint32_t nk_webview_abi_version(){return 1;}
const char *nk_webview_last_error() { return lastError.c_str(); }
nk_webview *nk_webview_create(int kind, uintptr_t parent, uintptr_t, int javascript, int privateBrowsing,
    const char *agent, nk_webview_navigation navigation, nk_webview_event event, void *userdata) {
    if (kind != NK_WEBVIEW_GTK || !parent || !GTK_IS_FIXED(reinterpret_cast<void *>(parent))) {
        lastError = "WebKitGTK requires the SDK GTK container host (X11 or Wayland)"; return nullptr;
    }
    auto children=gtk_container_get_children(GTK_CONTAINER(parent));auto count=g_list_length(children);g_list_free(children);
    if(count>=256){lastError="GTK WebView owner has reached its 256-view limit";return nullptr;}
    auto s = std::make_shared<State>(); s->parent = GTK_FIXED(parent); s->javascript = javascript;
    s->navigation = navigation; s->event = event; s->userdata = userdata;
    WebKitWebContext *context = privateBrowsing ? webkit_web_context_new_ephemeral() : webkit_web_context_get_default();
    s->view = WEBKIT_WEB_VIEW(webkit_web_view_new_with_context(context));
    if (privateBrowsing) g_object_unref(context);
    // Keep an owned reference independently of the GTK container's child reference.
    g_object_ref_sink(s->view);
    auto settings = webkit_web_view_get_settings(s->view);
    webkit_settings_set_enable_javascript(settings, javascript);
    if (agent) webkit_settings_set_user_agent(settings, agent);
    connect(s, "load-changed", G_CALLBACK(loading));
    connect(s, "load-failed", G_CALLBACK(failed));
    connect(s, "notify::title", G_CALLBACK(changed));
    connect(s, "notify::estimated-load-progress", G_CALLBACK(changed));
    connect(s, "decide-policy", G_CALLBACK(policy));
    connect(s, "focus-in-event", G_CALLBACK(focusIn));
    connect(s, "focus-out-event", G_CALLBACK(focusOut));
    s->container=GTK_LAYOUT(gtk_layout_new(nullptr,nullptr));
    gtk_fixed_put(s->parent,GTK_WIDGET(s->container),0,0);
    gtk_layout_put(s->container,GTK_WIDGET(s->view),0,0);
    gtk_widget_show(GTK_WIDGET(s->view));
    gtk_widget_hide(GTK_WIDGET(s->container));
    return new nk_webview{s};
}
int nk_webview_capabilities(nk_webview *v) { return (v->state->javascript ? NK_WEBVIEW_EVALUATE : 0) | NK_WEBVIEW_HISTORY | NK_WEBVIEW_PRIVATE | NK_WEBVIEW_INTERCEPT; }
void nk_webview_load_url(nk_webview *v, const char *url) { webkit_web_view_load_uri(v->state->view, url); }
void nk_webview_load_html(nk_webview *v, const char *html, const char *base) { webkit_web_view_load_html(v->state->view, html, base); }
void nk_webview_stop(nk_webview *v) { webkit_web_view_stop_loading(v->state->view); }
void nk_webview_reload(nk_webview *v) { webkit_web_view_reload(v->state->view); }
int nk_webview_back(nk_webview *v) { auto s=v->state; if (!webkit_web_view_can_go_back(s->view)) return 0; webkit_web_view_go_back(s->view); return 1; }
int nk_webview_forward(nk_webview *v) { auto s=v->state; if (!webkit_web_view_can_go_forward(s->view)) return 0; webkit_web_view_go_forward(s->view); return 1; }
void nk_webview_bounds(nk_webview *v,double x,double y,double w,double h){auto s=v->state;s->x=x;s->y=y;s->width=w;s->height=h;s->layout();}
void nk_webview_clip(nk_webview *v,double x,double y,double w,double h,int enabled){auto s=v->state;s->cx=x;s->cy=y;s->cw=w;s->ch=h;s->clipped=enabled;s->layout();}
void nk_webview_visible(nk_webview *v,int show){auto s=v->state;if(show)gtk_widget_show(GTK_WIDGET(s->container));else gtk_widget_hide(GTK_WIDGET(s->container));nk_gtk_host_overlay_changed(reinterpret_cast<uintptr_t>(s->parent));}
void nk_webview_focus(nk_webview *v){gtk_widget_grab_focus(GTK_WIDGET(v->state->view));}
void nk_webview_clear_focus(nk_webview *v){auto top=gtk_widget_get_toplevel(GTK_WIDGET(v->state->view));if(GTK_IS_WINDOW(top))gtk_window_set_focus(GTK_WINDOW(top),nullptr);}
void nk_webview_evaluate(nk_webview *v, uint64_t token, const char *script) {
    auto s=v->state;
    ++s->active;auto cancel = g_cancellable_new(); s->scripts[token] = cancel;
    webkit_web_view_evaluate_javascript(s->view, script, -1, nullptr, nullptr, cancel, evaluated, new Script{s,token});
}
void nk_webview_cancel_script(nk_webview *v, uint64_t token) {
    auto s=v->state; auto found=s->scripts.find(token); if(found==s->scripts.end())return;
    auto cancel=found->second; s->scripts.erase(found); g_cancellable_cancel(cancel); g_object_unref(cancel);
}
void nk_webview_pump(nk_webview *) { for (int count=0; count<64 && g_main_context_pending(nullptr); ++count) g_main_context_iteration(nullptr,FALSE); }
void nk_webview_close(nk_webview *v) {
    if(v->state->closed)return;
    auto s=v->state; s->closed=true; s->navigation=nullptr; s->event=nullptr; s->userdata=nullptr;
    auto scripts=std::move(s->scripts); s->scripts.clear();
    for(auto &entry:scripts){g_cancellable_cancel(entry.second);g_object_unref(entry.second);}
    auto view=s->view; s->view=nullptr;
    webkit_web_view_stop_loading(view); gtk_widget_destroy(GTK_WIDGET(s->container)); g_object_unref(view);nk_gtk_host_overlay_changed(reinterpret_cast<uintptr_t>(s->parent));
}
int nk_webview_finished(nk_webview *v){return v->state->active==0;}
void nk_webview_destroy(nk_webview *v){if(!v->state->closed)nk_webview_close(v);if(nk_webview_finished(v))delete v;}
}
