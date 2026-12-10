#include "nativekit_webview.h"
#include <android/native_activity.h>
#include <jni.h>
#include <memory>
#include <string>
#include <unordered_map>
#include <codecvt>
#include <locale>

namespace {
thread_local std::string lastError;
struct State {
    JNIEnv *env = nullptr;
    jobject view = nullptr;
    jclass type = nullptr;
    uint64_t id = 0;
    bool closed = false, javascript = true;
    nk_webview_navigation navigation = nullptr;
    nk_webview_event event = nullptr;
    void *userdata = nullptr;
    std::unordered_map<std::string,jmethodID> methods;
};
using Shared=std::shared_ptr<State>;
// Android's callbacks and all calls are confined to the same main looper.
thread_local uint64_t nextId = 0;
thread_local std::unordered_map<uint64_t,Shared> owners;
std::string utf(JNIEnv *env,jstring value){
    if(!value)return {};auto chars=env->GetStringChars(value,nullptr);if(!chars)return {};
    std::string result;try{std::wstring_convert<std::codecvt_utf8_utf16<char16_t>,char16_t> codec;
        auto first=reinterpret_cast<const char16_t *>(chars);result=codec.to_bytes(first,first+env->GetStringLength(value));}catch(...){}
    env->ReleaseStringChars(value,chars);return result;
}
jstring string(JNIEnv *env,const char *value){
    if(!value)return nullptr;try{std::wstring_convert<std::codecvt_utf8_utf16<char16_t>,char16_t> codec;
        auto text=codec.from_bytes(value);return env->NewString(reinterpret_cast<const jchar *>(text.data()),jsize(text.size()));}catch(...){return nullptr;}
}
jint navigation(JNIEnv *env,jclass,jlong id,jstring url,jboolean main,jboolean gesture) {
    auto found=owners.find(id); if(found==owners.end())return 1; auto s=found->second;
    if(s->closed || !s->navigation)return 1;
    auto text=utf(env,url); return s->navigation(text.c_str(),main,gesture,s->userdata);
}
void event(JNIEnv *env,jclass,jlong id,jint type,jlong token,jstring text,jstring detail,jdouble progress,jint flags,jint error) {
    auto found=owners.find(id); if(found==owners.end())return; auto s=found->second;
    if(s->closed || !s->event)return;
    auto a=utf(env,text),b=utf(env,detail);
    s->event(type,uint64_t(token),text?a.c_str():nullptr,detail?b.c_str():nullptr,progress,flags,error,s->userdata);
}
bool exception(JNIEnv *env) { if(!env->ExceptionCheck())return false;env->ExceptionClear();return true; }
void report(Shared s) {
    if(exception(s->env) && !s->closed && s->event) s->event(NK_WEBVIEW_STATE,0,nullptr,"Android WebView operation failed",0,0,-1,s->userdata);
}
void call(Shared s,const char *name,jvalue *args=nullptr) { s->env->CallVoidMethodA(s->view,s->methods.at(name),args);report(s); }
}
struct nk_webview { Shared state; };
extern "C" {
uint32_t nk_webview_abi_version(){return 1;}
const char *nk_webview_last_error(){return lastError.c_str();}
nk_webview *nk_webview_create(int kind,uintptr_t parent,uintptr_t,int javascript,int privateBrowsing,const char *agent,
    nk_webview_navigation nav,nk_webview_event events,void *userdata) {
    if(kind!=NK_WEBVIEW_ANDROID || !parent || privateBrowsing){lastError="Android WebView has no isolated private profile";return nullptr;}
    auto activity=reinterpret_cast<ANativeActivity *>(parent); auto env=activity->env;
    auto s=std::make_shared<State>();s->env=env;s->javascript=javascript;s->navigation=nav;s->event=events;s->userdata=userdata;s->id=++nextId;
    jclass activityClass=env->GetObjectClass(activity->clazz);
    jmethodID getLoader=env->GetMethodID(activityClass,"getClassLoader","()Ljava/lang/ClassLoader;");
    jobject loader=env->CallObjectMethod(activity->clazz,getLoader);
    jclass loaderClass=env->FindClass("java/lang/ClassLoader");
    jmethodID loadClass=env->GetMethodID(loaderClass,"loadClass","(Ljava/lang/String;)Ljava/lang/Class;");
    jstring name=string(env,"com.mcal.nativekit.webview.NativeKitWebView");
    auto local=static_cast<jclass>(env->CallObjectMethod(loader,loadClass,name));
    env->DeleteLocalRef(name);env->DeleteLocalRef(loaderClass);env->DeleteLocalRef(loader);env->DeleteLocalRef(activityClass);
    if(exception(env)||!local){lastError="SDK NativeKitWebView Android host class is missing";return nullptr;}
    s->type=static_cast<jclass>(env->NewGlobalRef(local));env->DeleteLocalRef(local);
    JNINativeMethod callbacks[]={
        {const_cast<char *>("navigation"),const_cast<char *>("(JLjava/lang/String;ZZ)I"),reinterpret_cast<void *>(navigation)},
        {const_cast<char *>("event"),const_cast<char *>("(JIJLjava/lang/String;Ljava/lang/String;DII)V"),reinterpret_cast<void *>(event)}
    };
    bool ok=env->RegisterNatives(s->type,callbacks,2)==0;
    const std::pair<const char *,const char *> signatures[]={
        {"loadUrl","(Ljava/lang/String;)V"},{"loadHtml","(Ljava/lang/String;Ljava/lang/String;)V"},{"stop","()V"},
        {"reload","()V"},{"back","()Z"},{"forward","()Z"},{"bounds","(DDDD)V"},{"visible","(Z)V"},{"focus","()V"},
        {"clip","(DDDDZ)V"},{"clearFocus","()V"},{"evaluate","(JLjava/lang/String;)V"},{"cancel","(J)V"},{"close","()V"}
    };
    for(auto &signature:signatures){auto method=env->GetMethodID(s->type,signature.first,signature.second);if(!method)ok=false;s->methods[signature.first]=method;}
    auto create=env->GetStaticMethodID(s->type,"create","(Landroid/app/Activity;JZLjava/lang/String;)Lcom/mcal/nativekit/webview/NativeKitWebView;");
    ok=ok && create && !exception(env);
    if(!ok){env->DeleteGlobalRef(s->type);lastError="Incompatible Android WebView host ABI";return nullptr;}
    owners[s->id]=s;
    jstring userAgent=agent?string(env,agent):nullptr;
    jobject object=env->CallStaticObjectMethod(s->type,create,activity->clazz,jlong(s->id),jboolean(javascript),userAgent);
    if(userAgent)env->DeleteLocalRef(userAgent);
    if(exception(env)||!object){owners.erase(s->id);env->DeleteGlobalRef(s->type);lastError="Android could not create system WebView";return nullptr;}
    s->view=env->NewGlobalRef(object);env->DeleteLocalRef(object);
    return new nk_webview{s};
}
int nk_webview_capabilities(nk_webview *v){return (v->state->javascript?NK_WEBVIEW_EVALUATE:0)|NK_WEBVIEW_HISTORY|NK_WEBVIEW_INTERCEPT|NK_WEBVIEW_MAIN_FRAME;}
void nk_webview_load_url(nk_webview *v,const char *url){auto s=v->state;auto value=string(s->env,url);jvalue args[1]{};args[0].l=value;call(s,"loadUrl",args);s->env->DeleteLocalRef(value);}
void nk_webview_load_html(nk_webview *v,const char *html,const char *base){auto s=v->state;auto a=string(s->env,html);auto b=base?string(s->env,base):nullptr;jvalue args[2]{};args[0].l=a;args[1].l=b;call(s,"loadHtml",args);s->env->DeleteLocalRef(a);if(b)s->env->DeleteLocalRef(b);}
void nk_webview_stop(nk_webview *v){call(v->state,"stop");}
void nk_webview_reload(nk_webview *v){call(v->state,"reload");}
int nk_webview_back(nk_webview *v){auto s=v->state;int result=s->env->CallBooleanMethod(s->view,s->methods.at("back"));report(s);return result;}
int nk_webview_forward(nk_webview *v){auto s=v->state;int result=s->env->CallBooleanMethod(s->view,s->methods.at("forward"));report(s);return result;}
void nk_webview_bounds(nk_webview *v,double x,double y,double w,double h){jvalue args[4]{};args[0].d=x;args[1].d=y;args[2].d=w;args[3].d=h;call(v->state,"bounds",args);}
void nk_webview_clip(nk_webview *v,double x,double y,double w,double h,int enabled){jvalue args[5]{};args[0].d=x;args[1].d=y;args[2].d=w;args[3].d=h;args[4].z=enabled;call(v->state,"clip",args);}
void nk_webview_clear_focus(nk_webview *v){call(v->state,"clearFocus");}
void nk_webview_visible(nk_webview *v,int show){jvalue args[1]{};args[0].z=show;call(v->state,"visible",args);}
void nk_webview_focus(nk_webview *v){call(v->state,"focus");}
void nk_webview_evaluate(nk_webview *v,uint64_t token,const char *script){auto s=v->state;auto value=string(s->env,script);jvalue args[2]{};args[0].j=token;args[1].l=value;call(s,"evaluate",args);s->env->DeleteLocalRef(value);}
void nk_webview_cancel_script(nk_webview *v,uint64_t token){jvalue args[1]{};args[0].j=token;call(v->state,"cancel",args);}
void nk_webview_pump(nk_webview *){}
void nk_webview_close(nk_webview *v){auto s=v->state;if(s->closed)return;s->closed=true;s->navigation=nullptr;s->event=nullptr;s->userdata=nullptr;owners.erase(s->id);call(s,"close");s->env->DeleteGlobalRef(s->view);s->env->DeleteGlobalRef(s->type);s->view=nullptr;s->type=nullptr;}
int nk_webview_finished(nk_webview *){return 1;}
void nk_webview_destroy(nk_webview *v){nk_webview_close(v);delete v;}
}
