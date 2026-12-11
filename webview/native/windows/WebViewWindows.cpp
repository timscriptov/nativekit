#include "nativekit_webview.h"
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#include <WebView2.h>
#include <atomic>
#include <functional>
#include <memory>
#include <string>
#include <unordered_set>
#include <vector>
#include <algorithm>

namespace {
thread_local std::string lastError;
std::wstring wide(const char *text) {
    if(!text)return {}; int size=MultiByteToWideChar(CP_UTF8,MB_ERR_INVALID_CHARS,text,-1,nullptr,0);
    if(size<=0)return {}; std::wstring result(size,L'\0'); MultiByteToWideChar(CP_UTF8,MB_ERR_INVALID_CHARS,text,-1,result.data(),size);result.pop_back();return result;
}
std::string utf(const wchar_t *text) {
    if(!text)return {};int size=WideCharToMultiByte(CP_UTF8,0,text,-1,nullptr,0,nullptr,nullptr);
    std::string result(size,'\0');WideCharToMultiByte(CP_UTF8,0,text,-1,result.data(),size,nullptr,nullptr);result.pop_back();return result;
}
std::string quoted(const char *text) {
    std::string result="\"";const char hex[]="0123456789abcdef";
    for(auto p=reinterpret_cast<const unsigned char *>(text);*p;++p){auto c=*p;
        if(c=='"'||c=='\\'){result+='\\';result+=char(c);}else if(c<32){result+="\\u00";result+=hex[c>>4];result+=hex[c&15];}else result+=char(c);}
    return result+'"';
}
template<class T> struct Com {
    T *value=nullptr;
    ~Com(){reset();} void reset(T *next=nullptr){if(value)value->Release();value=next;}
    T *operator->()const{return value;} T **out(){reset();return &value;} explicit operator bool()const{return value!=nullptr;}
};
template<class Interface,class...Args> class Handler final : public Interface {
    std::atomic<ULONG> references{1};std::function<HRESULT(Args...)> callback;
public:
    explicit Handler(std::function<HRESULT(Args...)> value):callback(std::move(value)){}
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID iid,void **result) override {
        if(!result)return E_POINTER;*result=nullptr;
        if(IsEqualIID(iid,IID_IUnknown)||IsEqualIID(iid,__uuidof(Interface))){*result=static_cast<Interface *>(this);AddRef();return S_OK;}return E_NOINTERFACE;
    }
    ULONG STDMETHODCALLTYPE AddRef() override {return ++references;}
    ULONG STDMETHODCALLTYPE Release() override {auto remaining=--references;if(!remaining)delete this;return remaining;}
    HRESULT STDMETHODCALLTYPE Invoke(Args...args) override {try{return callback(args...);}catch(...){return E_FAIL;}}
};
template<class I,class...Args> Handler<I,Args...> *handler(std::function<HRESULT(Args...)> fn){return new Handler<I,Args...>(std::move(fn));}
struct State {
    HWND parent=nullptr,container=nullptr;Com<ICoreWebView2Controller> controller;Com<ICoreWebView2> core;
    bool closed=false,loading=false,javascript=true,visible=false;
    unsigned active=0;
    RECT bounds{0,0,1,1},clip{};bool clipped=false; std::wstring agent;
    void layout(){
        RECT outer=bounds;if(clipped){outer.left=std::max(bounds.left,clip.left);outer.top=std::max(bounds.top,clip.top);outer.right=std::max(outer.left,std::min(bounds.right,clip.right));outer.bottom=std::max(outer.top,std::min(bounds.bottom,clip.bottom));}
        SetWindowPos(container,nullptr,outer.left,outer.top,outer.right-outer.left,outer.bottom-outer.top,SWP_NOACTIVATE|SWP_NOZORDER);
        if(controller){RECT inner{bounds.left-outer.left,bounds.top-outer.top,bounds.right-outer.left,bounds.bottom-outer.top};controller->put_Bounds(inner);}
    }
    nk_webview_navigation navigation=nullptr;nk_webview_event event=nullptr;void *userdata=nullptr;
    std::vector<std::function<void(State &)>> queue;
    std::unordered_set<uint64_t> scripts;
    EventRegistrationToken starting{},completed{},title{},history{},source{},newWindow{},gotFocus{},lostFocus{};
    void emit(int type,uint64_t token=0,const char *text=nullptr,const char *detail=nullptr,int error=0){
        if(closed||!event)return;BOOL back=FALSE,forward=FALSE;if(core){core->get_CanGoBack(&back);core->get_CanGoForward(&forward);}
        event(type,token,text,detail,loading?0.0:1.0,(loading?1:0)|(back?2:0)|(forward?4:0),error,userdata);
    }
    void state(int error=0,const char *message=nullptr){
        if(closed)return;LPWSTR a=nullptr,b=nullptr;if(core){core->get_Source(&a);core->get_DocumentTitle(&b);}
        auto url=utf(a),caption=utf(b);CoTaskMemFree(a);CoTaskMemFree(b);emit(NK_WEBVIEW_STATE,0,url.c_str(),message?message:caption.c_str(),error);
    }
    void run(std::function<void(State &)> work){if(closed)return;if(core)work(*this);else queue.push_back(std::move(work));}
};
using Shared=std::shared_ptr<State>;
void initialized(Shared s) {
    Com<ICoreWebView2Settings> settings;if(FAILED(s->core->get_Settings(settings.out()))||!settings){s->state(-1,"Cannot configure WebView2 settings");return;}settings->put_IsScriptEnabled(s->javascript);
    settings->put_AreDefaultContextMenusEnabled(TRUE);
    if(!s->agent.empty()) {
        Com<ICoreWebView2Settings2> newer;
        if(SUCCEEDED(settings->QueryInterface(__uuidof(ICoreWebView2Settings2),reinterpret_cast<void **>(newer.out()))))newer->put_UserAgent(s->agent.c_str());
        else {s->state(-1,"Installed WebView2 runtime does not support a custom user agent");return;}
    }
    auto onStarting=handler<ICoreWebView2NavigationStartingEventHandler,ICoreWebView2 *,ICoreWebView2NavigationStartingEventArgs *>([s](auto,auto args){
        if(s->closed){args->put_Cancel(TRUE);return S_OK;}LPWSTR raw=nullptr;BOOL gesture=FALSE;args->get_Uri(&raw);args->get_IsUserInitiated(&gesture);auto url=utf(raw);CoTaskMemFree(raw);
        int cancel=s->navigation?s->navigation(url.c_str(),1,gesture,s->userdata):0;
        if(cancel||s->closed){args->put_Cancel(TRUE);return S_OK;}s->loading=true;s->scripts.clear();s->emit(NK_WEBVIEW_NAVIGATION_STARTED);s->state();return S_OK;
    });s->core->add_NavigationStarting(onStarting,&s->starting);onStarting->Release();
    auto onCompleted=handler<ICoreWebView2NavigationCompletedEventHandler,ICoreWebView2 *,ICoreWebView2NavigationCompletedEventArgs *>([s](auto,auto args){
        if(s->closed)return S_OK;BOOL success=FALSE;args->get_IsSuccess(&success);s->loading=false;
        COREWEBVIEW2_WEB_ERROR_STATUS error=COREWEBVIEW2_WEB_ERROR_STATUS_UNKNOWN;args->get_WebErrorStatus(&error);
        s->state(success?0:(error?int(error):-1),success?nullptr:"WebView2 navigation failed");return S_OK;
    });s->core->add_NavigationCompleted(onCompleted,&s->completed);onCompleted->Release();
    auto onTitle=handler<ICoreWebView2DocumentTitleChangedEventHandler,ICoreWebView2 *,IUnknown *>([s](auto,auto){s->state();return S_OK;});s->core->add_DocumentTitleChanged(onTitle,&s->title);onTitle->Release();
    auto onHistory=handler<ICoreWebView2HistoryChangedEventHandler,ICoreWebView2 *,IUnknown *>([s](auto,auto){s->state();return S_OK;});s->core->add_HistoryChanged(onHistory,&s->history);onHistory->Release();
    auto onSource=handler<ICoreWebView2SourceChangedEventHandler,ICoreWebView2 *,ICoreWebView2SourceChangedEventArgs *>([s](auto,auto){s->state();return S_OK;});s->core->add_SourceChanged(onSource,&s->source);onSource->Release();
    auto onWindow=handler<ICoreWebView2NewWindowRequestedEventHandler,ICoreWebView2 *,ICoreWebView2NewWindowRequestedEventArgs *>([s](auto,auto args){
        args->put_Handled(TRUE);if(s->closed)return S_OK;LPWSTR raw=nullptr;BOOL gesture=FALSE;args->get_Uri(&raw);args->get_IsUserInitiated(&gesture);auto url=utf(raw);CoTaskMemFree(raw);
        if(s->navigation)s->navigation(url.c_str(),1,gesture,s->userdata);return S_OK;
    });s->core->add_NewWindowRequested(onWindow,&s->newWindow);onWindow->Release();
    auto onFocus=handler<ICoreWebView2FocusChangedEventHandler,ICoreWebView2Controller *,IUnknown *>([s](auto,auto){if(!s->closed&&s->event)s->event(NK_WEBVIEW_FOCUS,0,nullptr,nullptr,0,1,0,s->userdata);return S_OK;});s->controller->add_GotFocus(onFocus,&s->gotFocus);onFocus->Release();
    auto onBlur=handler<ICoreWebView2FocusChangedEventHandler,ICoreWebView2Controller *,IUnknown *>([s](auto,auto){if(!s->closed&&s->event)s->event(NK_WEBVIEW_FOCUS,0,nullptr,nullptr,0,0,0,s->userdata);return S_OK;});s->controller->add_LostFocus(onBlur,&s->lostFocus);onBlur->Release();
    s->layout();s->controller->put_IsVisible(s->visible);
    auto queue=std::move(s->queue);s->queue.clear();for(auto &work:queue){if(s->closed)break;work(*s);}s->state();
}
}
struct nk_webview{Shared state;};
extern "C" {
uint32_t nk_webview_abi_version(){return 1;}
const char *nk_webview_last_error(){return lastError.c_str();}
nk_webview *nk_webview_create(int kind,uintptr_t parent,uintptr_t,int javascript,int privateBrowsing,const char *agent,
    nk_webview_navigation nav,nk_webview_event event,void *userdata){
    if(kind!=NK_WEBVIEW_WINDOWS || !IsWindow(reinterpret_cast<HWND>(parent)) || privateBrowsing){lastError="WebView2 requires an SDK HWND; isolated private profiles are unavailable in this backend";return nullptr;}
    auto s=std::make_shared<State>();s->parent=reinterpret_cast<HWND>(parent);s->javascript=javascript;s->agent=wide(agent);s->navigation=nav;s->event=event;s->userdata=userdata;
    s->container=CreateWindowExW(0,L"STATIC",L"",WS_CHILD|WS_CLIPCHILDREN|WS_CLIPSIBLINGS,0,0,1,1,s->parent,nullptr,GetModuleHandleW(nullptr),nullptr);
    if(!s->container){lastError="Cannot create WebView2 clipping host window";return nullptr;}
    ++s->active;
    auto environment=handler<ICoreWebView2CreateCoreWebView2EnvironmentCompletedHandler,HRESULT,ICoreWebView2Environment *>([s](HRESULT error,auto environment){
        --s->active;
        if(s->closed)return S_OK;if(FAILED(error)||!environment){s->state(int(error),"WebView2 environment failed; install Microsoft Edge WebView2 Runtime");return S_OK;}
        ++s->active;
        auto controller=handler<ICoreWebView2CreateCoreWebView2ControllerCompletedHandler,HRESULT,ICoreWebView2Controller *>([s](HRESULT error,auto controller){
            --s->active;
            if(s->closed){if(controller)controller->Close();return S_OK;}if(FAILED(error)||!controller){s->state(int(error),"WebView2 controller creation failed");return S_OK;}
            controller->AddRef();s->controller.reset(controller);controller->get_CoreWebView2(s->core.out());if(s->core)initialized(s);return S_OK;
        });auto result=environment->CreateCoreWebView2Controller(s->container,controller);controller->Release();if(FAILED(result)){--s->active;s->state(int(result),"Cannot attach WebView2 controller");}return S_OK;
    });
    // Loader is linked into the SDK backend. Runtime discovery is performed by Microsoft's loader.
    auto result=CreateCoreWebView2EnvironmentWithOptions(nullptr,nullptr,nullptr,environment);environment->Release();
    if(FAILED(result)){s->closed=true;s->navigation=nullptr;s->event=nullptr;s->userdata=nullptr;DestroyWindow(s->container);s->container=nullptr;lastError="Cannot initialize Microsoft Edge WebView2 Runtime";return nullptr;}
    return new nk_webview{s};
}
int nk_webview_capabilities(nk_webview *v){return (v->state->javascript?NK_WEBVIEW_EVALUATE:0)|NK_WEBVIEW_HISTORY|NK_WEBVIEW_INTERCEPT|NK_WEBVIEW_MAIN_FRAME;}
void nk_webview_load_url(nk_webview *v,const char *url){auto value=wide(url);v->state->run([value](State &s){s.core->Navigate(value.c_str());});}
void nk_webview_load_html(nk_webview *v,const char *html,const char *base){
    std::string document=html;
    if(base){std::string escaped;for(const char *p=base;*p;++p){if(*p=='&')escaped+="&amp;";else if(*p=='"')escaped+="&quot;";else if(*p=='<')escaped+="&lt;";else escaped+=*p;}document="<!doctype html><base href=\""+escaped+"\">"+document;}
    auto value=wide(document.c_str());v->state->run([value](State &s){s.core->NavigateToString(value.c_str());});
}
void nk_webview_stop(nk_webview *v){auto s=v->state;s->queue.clear();s->scripts.clear();if(s->core)s->core->Stop();s->loading=false;s->state();}
void nk_webview_reload(nk_webview *v){v->state->run([](State &s){s.core->Reload();});}
int nk_webview_back(nk_webview *v){auto s=v->state;BOOL result=FALSE;if(s->core)s->core->get_CanGoBack(&result);if(result)s->core->GoBack();return result;}
int nk_webview_forward(nk_webview *v){auto s=v->state;BOOL result=FALSE;if(s->core)s->core->get_CanGoForward(&result);if(result)s->core->GoForward();return result;}
void nk_webview_bounds(nk_webview *v,double x,double y,double w,double h){auto s=v->state;s->bounds=RECT{LONG(x),LONG(y),LONG(x+w),LONG(y+h)};s->layout();}
void nk_webview_clip(nk_webview *v,double x,double y,double w,double h,int enabled){auto s=v->state;s->clip=RECT{LONG(x),LONG(y),LONG(x+w),LONG(y+h)};s->clipped=enabled;s->layout();}
void nk_webview_clear_focus(nk_webview *v){auto s=v->state;if(IsChild(s->container,GetFocus()))SetFocus(s->parent);}
void nk_webview_visible(nk_webview *v,int show){auto s=v->state;s->visible=show;ShowWindow(s->container,show?SW_SHOWNOACTIVATE:SW_HIDE);if(s->controller)s->controller->put_IsVisible(show);}
void nk_webview_focus(nk_webview *v){v->state->run([](State &s){s.controller->MoveFocus(COREWEBVIEW2_MOVE_FOCUS_REASON_PROGRAMMATIC);});}
void nk_webview_evaluate(nk_webview *v,uint64_t token,const char *script){auto s=v->state;s->scripts.insert(token);
    auto expression=wide(("(()=>{try{const v=(0,eval)("+quoted(script)+");if(v===undefined)return[0];return[1,JSON.parse(JSON.stringify(v))];}catch(e){return[2,String(e)];}})()").c_str());
    s->run([s,token,expression](State &state){if(!state.scripts.count(token))return;
        ++state.active;
        auto completion=handler<ICoreWebView2ExecuteScriptCompletedHandler,HRESULT,LPCWSTR>([s,token](HRESULT error,LPCWSTR result){
            --s->active;
            if(s->closed||!s->scripts.erase(token))return S_OK;auto text=utf(result);
            if(FAILED(error))s->emit(NK_WEBVIEW_SCRIPT,token,nullptr,"WebView2 JavaScript evaluation failed",int(error));
            else if(text=="[0]")s->emit(NK_WEBVIEW_SCRIPT,token);
            else if(text.size()>=4&&text.substr(0,3)=="[1,"){auto json=text.substr(3,text.size()-4);s->emit(NK_WEBVIEW_SCRIPT,token,json.c_str());}
            else s->emit(NK_WEBVIEW_SCRIPT,token,nullptr,text.c_str(),-1);return S_OK;
        });auto result=state.core->ExecuteScript(expression.c_str(),completion);completion->Release();if(FAILED(result)){--state.active;if(state.scripts.erase(token))state.emit(NK_WEBVIEW_SCRIPT,token,nullptr,"Cannot evaluate JavaScript",int(result));}
    });
}
void nk_webview_cancel_script(nk_webview *v,uint64_t token){v->state->scripts.erase(token);}
void nk_webview_pump(nk_webview *){
    MSG message{};for(int count=0;count<64&&PeekMessageW(&message,nullptr,0,0,PM_REMOVE);++count){
        if(message.message==WM_QUIT){PostQuitMessage(int(message.wParam));break;}
        TranslateMessage(&message);DispatchMessageW(&message);
    }
}
void nk_webview_close(nk_webview *v){auto s=v->state;if(s->closed)return;s->closed=true;s->navigation=nullptr;s->event=nullptr;s->userdata=nullptr;s->queue.clear();s->scripts.clear();
    if(s->core){s->core->remove_NavigationStarting(s->starting);s->core->remove_NavigationCompleted(s->completed);s->core->remove_DocumentTitleChanged(s->title);s->core->remove_HistoryChanged(s->history);s->core->remove_SourceChanged(s->source);s->core->remove_NewWindowRequested(s->newWindow);}
    if(s->controller){s->controller->remove_GotFocus(s->gotFocus);s->controller->remove_LostFocus(s->lostFocus);s->controller->Close();}s->core.reset();s->controller.reset();DestroyWindow(s->container);s->container=nullptr;
}
int nk_webview_finished(nk_webview *v){return v->state->active==0;}
void nk_webview_destroy(nk_webview *v){nk_webview_close(v);if(nk_webview_finished(v))delete v;
}
}
