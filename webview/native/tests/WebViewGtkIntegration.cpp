// Runs against a real WebKit process/display. Never substitute the callback-only fake for this gate.
#include "nativekit_webview.h"
#include <gtk/gtk.h>
#include <cassert>
#include <chrono>
#include <thread>
#include <string>
struct Result { bool loaded=false,script=false,closed=false;unsigned callbacks=0;std::string json; };
int navigation(const char *url,int,int,void *) { return std::string(url).find("blocked.invalid")!=std::string::npos; }
void event(int type,uint64_t token,const char *text,const char *,double progress,int flags,int error,void *data){
    auto result=static_cast<Result *>(data);assert(!result->closed);++result->callbacks;
    if(type==NK_WEBVIEW_STATE&&!error&&!(flags&NK_WEBVIEW_LOADING)&&progress>=1)result->loaded=true;
    if(type==NK_WEBVIEW_SCRIPT&&token==42){assert(!error);result->script=true;result->json=text?text:"undefined";}
}
template<class Predicate> void until(nk_webview *view,Predicate ready){
    auto deadline=std::chrono::steady_clock::now()+std::chrono::seconds(20);
    while(!ready()&&std::chrono::steady_clock::now()<deadline){nk_webview_pump(view);std::this_thread::sleep_for(std::chrono::milliseconds(1));}
    assert(ready());
}
int main(int argc,char **argv){
    assert(nk_webview_abi_version()==1);
    if(!gtk_init_check(&argc,&argv))return 77;
    auto window=gtk_window_new(GTK_WINDOW_TOPLEVEL);auto fixed=gtk_fixed_new();gtk_container_add(GTK_CONTAINER(window),fixed);
    gtk_window_set_default_size(GTK_WINDOW(window),640,480);gtk_widget_show_all(window);
    Result result;auto view=nk_webview_create(NK_WEBVIEW_GTK,reinterpret_cast<uintptr_t>(fixed),0,1,1,nullptr,navigation,event,&result);assert(view);
    assert((nk_webview_capabilities(view)&NK_WEBVIEW_PRIVATE)!=0);
    nk_webview_bounds(view,-20,30,400,300);nk_webview_clip(view,0,30,200,100,1);nk_webview_visible(view,1);
    nk_webview_load_html(view,"<!doctype html><title>NativeKit</title><input id='field'><p>system web engine</p>",nullptr);
    until(view,[&]{return result.loaded;});nk_webview_evaluate(view,42,"({answer:6*7,label:'🌐'})");
    until(view,[&]{return result.script;});assert(result.json.find("42")!=std::string::npos);assert(result.json.find("🌐")!=std::string::npos);
    for(uint64_t id=100;id<132;++id){nk_webview_evaluate(view,id,"({value:123})");nk_webview_cancel_script(view,id);}
    nk_webview_close(view);result.closed=true;auto callbacks=result.callbacks;
    until(view,[&]{return nk_webview_finished(view);});assert(result.callbacks==callbacks);
    nk_webview_destroy(view);gtk_widget_destroy(window);
    return 0;
}
