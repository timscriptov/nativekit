// Real GTK/native-surface and system-WebKit integration. Run separately with GDK_BACKEND=x11/wayland.
#include "nativekit_gtk_host.h"
#include "nativekit_webview.h"
#include <gtk/gtk.h>
#include <cassert>
#include <chrono>
#include <string>
#include <thread>
#include <cstdio>

namespace {
struct WebState{bool loaded=false,evaluated=false,closed=false;std::string value;};
int navigation(const char *,int,int,void *){return 0;}
void webEvent(int type,uint64_t token,const char *text,const char *,double progress,int flags,int error,void *data){
    auto state=static_cast<WebState *>(data);assert(!state->closed);
    if(type==NK_WEBVIEW_STATE&&!error&&!(flags&NK_WEBVIEW_LOADING)&&progress>=1)state->loaded=true;
    if(type==NK_WEBVIEW_SCRIPT&&token==77){assert(!error);state->evaluated=true;state->value=text?text:"undefined";}
}
template<class Predicate>void until(nk_gtk_host *host,Predicate ready){
    auto deadline=std::chrono::steady_clock::now()+std::chrono::seconds(20);
    while(!ready()&&std::chrono::steady_clock::now()<deadline){assert(nk_gtk_host_pump(host)>=0);std::this_thread::sleep_for(std::chrono::milliseconds(1));}assert(ready());
}
GtkWidget *renderer(nk_gtk_host *host){
    auto fixed=reinterpret_cast<GtkWidget *>(nk_gtk_host_webview_container(host));auto top=gtk_widget_get_toplevel(fixed);
    auto overlay=gtk_bin_get_child(GTK_BIN(top));return gtk_bin_get_child(GTK_BIN(overlay));
}
void clear(nk_gtk_host *host){nk_gtk_event event{};while(nk_gtk_host_poll(host,&event)>0)nk_gtk_event_clear(&event);}
void key(GtkWidget *widget,guint value,guint16 hardware){
    auto input=gdk_event_new(GDK_KEY_PRESS);input->key.window=GDK_WINDOW(g_object_ref(gtk_widget_get_window(widget)));input->key.keyval=value;input->key.hardware_keycode=hardware;
    auto seat=gdk_display_get_default_seat(gtk_widget_get_display(widget));if(seat)gdk_event_set_device(input,gdk_seat_get_keyboard(seat));
    gboolean handled=FALSE;g_signal_emit_by_name(widget,"key-press-event",&input->key,&handled);gdk_event_free(input);assert(handled);
}
}
int main(){
    assert(nk_webview_abi_version()==1);
    nk_gtk_probe probe{};if(nk_gtk_host_probe(&probe)!=0){std::fprintf(stderr,"GTK prerequisites: %s\n",nk_gtk_host_last_error());return 77;}
    assert(probe.abi_version==1&&probe.gtk_ready&&probe.webkit_ready&&probe.renderer_native&&probe.overlay_native);
    auto host=nk_gtk_host_create("NativeKit GTK system surface integration",640,480,0);assert(host);assert(nk_gtk_host_realize(host)==0);
    nk_gtk_surface surface{};assert(nk_gtk_host_renderer_acquire(host,&surface)==0);assert(surface.display&&surface.window&&surface.generation);
    assert(nk_gtk_host_close(host)==NK_GTK_BUSY);
    nk_gtk_size size{};assert(nk_gtk_host_size(host,&size)==0);assert(size.drawable_width==size.logical_width*size.scale);assert(size.drawable_height==size.logical_height*size.scale);
    // Match Kotlin startup: acquire native child handles while logically hidden, then show.
    // Wayland is allowed to ignore a minimize request; visibility must not await a new state-bit event.
    assert(nk_gtk_host_pump(host)>=0);assert(nk_gtk_host_size(host,&size)==0);assert(!size.visible);
    assert(nk_gtk_host_set_visible(host,1)==0);
    until(host,[&]{assert(nk_gtk_host_size(host,&size)==0);return size.visible!=0;});
    assert(nk_gtk_host_set_visible(host,0)==0);
    until(host,[&]{assert(nk_gtk_host_size(host,&size)==0);return size.visible==0;});
    assert(nk_gtk_host_pump(host)>=0);
    assert(nk_gtk_host_set_visible(host,1)==0);
    until(host,[&]{assert(nk_gtk_host_size(host,&size)==0);return size.visible!=0;});
    nk_gtk_surface reshown{};assert(nk_gtk_host_renderer_acquire(host,&reshown)==0);
    assert(reshown.kind==surface.kind&&reshown.display==surface.display&&reshown.window==surface.window&&reshown.generation==surface.generation);
    assert(nk_gtk_host_renderer_release(host,reshown.generation)==0);
    WebState state;auto view=nk_webview_create(NK_WEBVIEW_GTK,nk_gtk_host_webview_container(host),0,1,1,nullptr,navigation,webEvent,&state);assert(view);
    nk_webview_bounds(view,-10,20,400,300);nk_webview_clip(view,20,20,200,120,1);nk_webview_visible(view,1);
    nk_webview_load_html(view,"<!doctype html><title>real native overlay</title><input id='field'><p>clipped WebKit</p>",nullptr);
    until(host,[&]{return state.loaded;});nk_webview_evaluate(view,77,"({engine:'WebKitGTK',answer:42})");until(host,[&]{return state.evaluated;});assert(state.value.find("42")!=std::string::npos);
    clear(host);auto widget=renderer(host);auto session=nk_gtk_host_ime_start(host,NK_GTK_IME_TEXT,NK_GTK_IME_SPELLCHECK);assert(session);
    const char *surrounding="hello 🌐";assert(nk_gtk_host_ime_surrounding(host,session,surrounding,10,10,10)==0);assert(nk_gtk_host_ime_surrounding(host,session,surrounding,10,7,10)==NK_GTK_INVALID);
    assert(nk_gtk_host_ime_caret(host,session,12,16,1,20)==0);key(widget,GDK_KEY_a,38);
    bool raw=false;nk_gtk_event event{};while(nk_gtk_host_poll(host,&event)>0){if(event.type==NK_GTK_EVENT_KEY){raw=true;assert(event.keyval==GDK_KEY_a&&event.hardware_keycode==38);}if(event.type==NK_GTK_EVENT_TEXT||event.type==NK_GTK_EVENT_PREEDIT)assert(event.session==session);nk_gtk_event_clear(&event);}assert(raw);
    assert(nk_gtk_host_ime_stop(host,session)==0);clear(host);for(int i=0;i<600;++i)key(widget,GDK_KEY_F1,67);bool overflow=false;while(nk_gtk_host_poll(host,&event)>0){overflow|=event.type==NK_GTK_EVENT_RESET&&event.error==NK_GTK_TOO_LARGE;nk_gtk_event_clear(&event);}assert(overflow);
    assert(nk_gtk_host_clipboard_set(host,"NativeKit 🌐",14,0)==0);assert(nk_gtk_host_clipboard_request(host,123,0)==0);bool clipboard=false;
    until(host,[&]{while(nk_gtk_host_poll(host,&event)>0){if(event.type==NK_GTK_EVENT_CLIPBOARD&&event.token==123){assert(!event.error);assert(std::string(event.text,event.text_length)=="NativeKit 🌐");clipboard=true;}nk_gtk_event_clear(&event);}return clipboard;});
    int parentStatus=nk_gtk_host_parent_request(host,125);
    if(parentStatus==0){bool parent=false;until(host,[&]{while(nk_gtk_host_poll(host,&event)>0){if(event.type==NK_GTK_EVENT_PARENT_HANDLE&&event.token==125){assert(!event.error);auto prefix=surface.kind==NK_GTK_SURFACE_X11?"x11:":"wayland:";assert(std::string(event.text,event.text_length).find(prefix)==0);parent=true;}nk_gtk_event_clear(&event);}return parent;});}
    else assert(parentStatus==NK_GTK_UNAVAILABLE);
    nk_gtk_host_ref(host);std::thread wake([host]{nk_gtk_host_wake(host);nk_gtk_host_unref(host);});wake.join();bool woke=false;while(nk_gtk_host_poll(host,&event)>0){woke|=event.type==NK_GTK_EVENT_WAKE;nk_gtk_event_clear(&event);}assert(woke);
    assert(nk_gtk_host_renderer_release(host,surface.generation)==0);assert(nk_gtk_host_close(host)==NK_GTK_BUSY);
    nk_webview_close(view);state.closed=true;until(host,[&]{return nk_webview_finished(view);});nk_webview_destroy(view);
    assert(nk_gtk_host_clipboard_request(host,124,0)==0);assert(nk_gtk_host_close(host)==0);until(host,[&]{return nk_gtk_host_finished(host);});
    assert(nk_gtk_host_poll(host,&event)==0);nk_gtk_host_unref(host);return 0;
}
