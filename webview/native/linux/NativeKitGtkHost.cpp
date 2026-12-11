#include "nativekit_gtk_host.h"
#include <gtk/gtk.h>
#include <webkit2/webkit2.h>
#ifdef GDK_WINDOWING_X11
#include <gdk/gdkx.h>
#endif
#ifdef GDK_WINDOWING_WAYLAND
#include <gdk/gdkwayland.h>
#include <wayland-client.h>
#endif
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <deque>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

namespace {
constexpr size_t MaxEvents=512,MaxText=64*1024,MaxQueuedText=1024*1024,MaxContacts=64;
thread_local std::string errorText;
std::mutex initialization;
GThread *gtkThread=nullptr;
int fail(int code,const char *message){errorText=message;return code;}
struct Event { nk_gtk_event value{}; std::string text; };
struct CallbackGate { nk_gtk_host *host=nullptr;std::atomic_uint pending{0}; };
struct ImeSession { nk_gtk_host *host;GtkIMContext *context;uint64_t id;bool active=true;std::string surrounding;uint32_t start=0,end=0; };

// Both widgets own native GdkWindows. On Wayland these are sibling subsurfaces: the transparent
// GTK overlay is created second, above the renderer. GTK never paints into the renderer's surface.
typedef struct _NkRenderer { GtkWidget parent; } NkRenderer;
typedef struct _NkRendererClass { GtkWidgetClass parent; } NkRendererClass;
G_DEFINE_TYPE(NkRenderer,nk_renderer,GTK_TYPE_WIDGET)
typedef struct _NkOverlay { GtkFixed parent; } NkOverlay;
typedef struct _NkOverlayClass { GtkFixedClass parent; } NkOverlayClass;
G_DEFINE_TYPE(NkOverlay,nk_overlay,GTK_TYPE_FIXED)
void nativeRealize(GtkWidget *widget){
    gtk_widget_set_realized(widget,TRUE);
    GtkAllocation allocation{};gtk_widget_get_allocation(widget,&allocation);
    GdkWindowAttr attributes{};
    attributes.x=allocation.x;attributes.y=allocation.y;attributes.width=std::max(1,allocation.width);attributes.height=std::max(1,allocation.height);
    attributes.wclass=GDK_INPUT_OUTPUT;attributes.window_type=GDK_WINDOW_CHILD;
#ifdef GDK_WINDOWING_WAYLAND
    if(GDK_IS_WAYLAND_DISPLAY(gtk_widget_get_display(widget)))attributes.window_type=GDK_WINDOW_SUBSURFACE;
#endif
    attributes.visual=gtk_widget_get_visual(widget);
    attributes.event_mask=gtk_widget_get_events(widget)|GDK_STRUCTURE_MASK;
    auto window=gdk_window_new(gtk_widget_get_parent_window(widget),&attributes,GDK_WA_X|GDK_WA_Y|GDK_WA_VISUAL);
    gtk_widget_set_window(widget,window);gdk_window_set_user_data(window,widget);
    if(attributes.window_type==GDK_WINDOW_SUBSURFACE){
        auto top=gtk_widget_get_toplevel(widget);gdk_window_set_transient_for(window,gtk_widget_get_window(top));
    }
    GdkRGBA transparent{0,0,0,0};gdk_window_set_background_rgba(window,&transparent);
}
void nativeAllocate(GtkWidget *widget,GtkAllocation *allocation){
    gtk_widget_set_allocation(widget,allocation);
    if(gtk_widget_get_realized(widget))gdk_window_move_resize(gtk_widget_get_window(widget),allocation->x,allocation->y,std::max(1,allocation->width),std::max(1,allocation->height));
}
void rendererInvalidated(GdkWindow *window,cairo_region_t *region);
void rendererRealize(GtkWidget *widget){nativeRealize(widget);gdk_window_set_invalidate_handler(gtk_widget_get_window(widget),rendererInvalidated);}
gboolean rendererDraw(GtkWidget *,cairo_t *){return TRUE;}
void nk_renderer_class_init(NkRendererClass *type){
    auto widget=GTK_WIDGET_CLASS(type);widget->realize=rendererRealize;widget->size_allocate=nativeAllocate;widget->draw=rendererDraw;
}
void nk_renderer_init(NkRenderer *renderer){
    auto widget=GTK_WIDGET(renderer);gtk_widget_set_has_window(widget,TRUE);gtk_widget_set_app_paintable(widget,TRUE);
    gtk_widget_set_can_focus(widget,TRUE);gtk_widget_set_hexpand(widget,TRUE);gtk_widget_set_vexpand(widget,TRUE);
    gtk_widget_set_redraw_on_allocate(widget,FALSE);
}
void overlayAllocate(GtkWidget *widget,GtkAllocation *allocation){
    GTK_WIDGET_CLASS(nk_overlay_parent_class)->size_allocate(widget,allocation);
    if(gtk_widget_get_realized(widget))gdk_window_move_resize(gtk_widget_get_window(widget),allocation->x,allocation->y,std::max(1,allocation->width),std::max(1,allocation->height));
}
gboolean overlayDraw(GtkWidget *widget,cairo_t *cr){
    cairo_save(cr);cairo_set_operator(cr,CAIRO_OPERATOR_SOURCE);cairo_set_source_rgba(cr,0,0,0,0);cairo_paint(cr);cairo_restore(cr);
    return GTK_WIDGET_CLASS(nk_overlay_parent_class)->draw(widget,cr);
}
void nk_overlay_class_init(NkOverlayClass *type){auto widget=GTK_WIDGET_CLASS(type);widget->realize=nativeRealize;widget->size_allocate=overlayAllocate;widget->draw=overlayDraw;}
void nk_overlay_init(NkOverlay *overlay){auto widget=GTK_WIDGET(overlay);gtk_widget_set_has_window(widget,TRUE);gtk_widget_set_app_paintable(widget,TRUE);gtk_widget_set_hexpand(widget,TRUE);gtk_widget_set_vexpand(widget,TRUE);gtk_widget_add_events(widget,GDK_EXPOSURE_MASK);}
}

struct nk_gtk_host {
    std::atomic_uint references{1};std::atomic_bool closed{false},wake{false};
    GThread *thread=g_thread_self();GMainContext *context=g_main_context_ref(g_main_context_default());
    GtkWidget *window=nullptr,*stack=nullptr,*renderer=nullptr,*overlay=nullptr;
    GdkWindow *rendererWindow=nullptr,*overlayWindow=nullptr,*parentWindow=nullptr;
    uintptr_t rendererNative=0,overlayNative=0;bool frameSurfacesRegistered=false;
    uint32_t surfaceKind=0;uint64_t generation=1;unsigned leases=0;
    bool realized=false,realizationAttempted=false,surfaceValid=false,requestedVisible=true,focused=false,rendererFocused=false,probing=false,resetting=false;
    nk_gtk_size lastSize{};
    std::deque<Event> events;size_t queuedText=0;bool closeRequested=false;
    std::unordered_set<guint16> keys;
    std::unordered_map<GdkEventSequence *,uint64_t> contacts;
    std::unordered_map<GdkDevice *,uint64_t> devices;
    uint64_t nextContact=0,nextDevice=0,nextIme=0;
    bool parentExported=false;std::string portalParent;std::vector<uint64_t> parentRequests;
    std::unique_ptr<ImeSession> ime;
    std::vector<Event> *transaction=nullptr;
    std::shared_ptr<CallbackGate> gate=std::make_shared<CallbackGate>();
    ~nk_gtk_host(){g_main_context_unref(context);}
    int check(bool allowClosed=false){
        if(g_thread_self()!=thread)return fail(NK_GTK_WRONG_THREAD,"GTK host belongs to its creating UI thread");
        if(!allowClosed&&closed)return fail(NK_GTK_CLOSED,"GTK host is closed");return NK_GTK_OK;
    }
    void reset(int error){
        events.clear();queuedText=0;keys.clear();contacts.clear();
        Event event;event.value.type=NK_GTK_EVENT_RESET;event.value.error=error;events.push_back(std::move(event));
        if(closeRequested){Event close;close.value.type=NK_GTK_EVENT_CLOSE;events.push_back(std::move(close));}
        if(ime&&ime->active&&!resetting){resetting=true;gtk_im_context_reset(ime->context);resetting=false;}
    }
    bool enqueue(Event event){
        if(closed||probing)return false;
        if(transaction&&(event.value.type==NK_GTK_EVENT_TEXT||event.value.type==NK_GTK_EVENT_PREEDIT||event.value.type==NK_GTK_EVENT_DELETE_SURROUNDING)){
            if(transaction->size()>=32||event.text.size()>MaxText){reset(NK_GTK_TOO_LARGE);return false;}
            transaction->push_back(std::move(event));return true;
        }
        if(event.text.size()>MaxText){reset(NK_GTK_TOO_LARGE);return false;}
        bool compress=event.value.type==NK_GTK_EVENT_SIZE||event.value.type==NK_GTK_EVENT_EXPOSE||
            (event.value.type==NK_GTK_EVENT_POINTER&&(event.value.action==NK_GTK_MOVE||event.value.action==NK_GTK_HOVER));
        if(compress&&!events.empty()){
            auto &tail=events.back();
            if(tail.value.type==event.value.type&&tail.value.contact==event.value.contact&&tail.value.device==event.value.device){queuedText-=tail.text.size();tail=std::move(event);queuedText+=tail.text.size();return true;}
        }
        if(events.size()>=MaxEvents||queuedText+event.text.size()>MaxQueuedText){reset(NK_GTK_TOO_LARGE);return false;}
        queuedText+=event.text.size();events.push_back(std::move(event));return true;
    }
    uint64_t device(GdkDevice *value){
        if(!value)return 0;auto found=devices.find(value);if(found!=devices.end())return found->second;
        if(devices.size()>=64)return 0;auto id=++nextDevice;devices[value]=id;return id;
    }
};

namespace {
uint32_t modifiers(guint value){
    return (value&GDK_SHIFT_MASK?NK_GTK_SHIFT:0)|(value&GDK_CONTROL_MASK?NK_GTK_CONTROL:0)|
        (value&GDK_MOD1_MASK?NK_GTK_ALT:0)|(value&(GDK_META_MASK|GDK_SUPER_MASK)?NK_GTK_META:0)|
        (value&GDK_LOCK_MASK?NK_GTK_CAPS:0)|(value&GDK_MOD2_MASK?NK_GTK_NUM:0)|(value&GDK_MOD5_MASK?NK_GTK_ALTGR:0);
}
uint32_t button(guint value){switch(value){case 1:return 1;case 3:return 2;case 2:return 3;case 8:return 4;case 9:return 5;default:return 0;}}
bool validText(const char *text,uint32_t length,size_t maximum){return length<=maximum&&(!length||text)&&g_utf8_validate(text?text:"",length,nullptr);}
void rendererInvalidated(GdkWindow *window,cairo_region_t *region){
    gpointer widget=nullptr;gdk_window_get_user_data(window,&widget);
    auto host=widget?static_cast<nk_gtk_host *>(g_object_get_data(G_OBJECT(widget),"nativekit-host")):nullptr;
    if(host&&!host->closed){Event event;event.value.type=NK_GTK_EVENT_EXPOSE;host->enqueue(std::move(event));}
    // GTK must not attach a Cairo buffer over the externally owned GPU swapchain.
    cairo_rectangle_int_t extents{};cairo_region_get_extents(region,&extents);cairo_region_subtract_rectangle(region,&extents);
}
void imeFocus(nk_gtk_host *host,bool focused){
    if(!host->ime||!host->ime->active)return;
    if(focused)gtk_im_context_focus_in(host->ime->context);
    else {gtk_im_context_focus_out(host->ime->context);gtk_im_context_reset(host->ime->context);}
}
void stopIme(nk_gtk_host *host){
    if(!host->ime)return;auto session=std::move(host->ime);session->active=false;
    g_signal_handlers_disconnect_by_data(session->context,session.get());gtk_im_context_focus_out(session->context);
    gtk_im_context_reset(session->context);gtk_im_context_set_client_window(session->context,nullptr);g_object_unref(session->context);
    Event clear;clear.value.type=NK_GTK_EVENT_PREEDIT;clear.value.session=session->id;host->enqueue(std::move(clear));
}
void readSize(nk_gtk_host *host,nk_gtk_size &size){
    GtkAllocation allocation{};gtk_widget_get_allocation(host->renderer,&allocation);
    size.logical_width=std::max(1,allocation.width);size.logical_height=std::max(1,allocation.height);
    size.scale=std::max(1,gtk_widget_get_scale_factor(host->renderer));
    size.drawable_width=size.logical_width*size.scale;size.drawable_height=size.logical_height*size.scale;
    // A show request need not produce a new window-state event (notably when a Wayland
    // compositor ignored the preceding minimize). Sample current GTK/GDK mapping instead of
    // retaining a false visibility latch from hidden realization. Focus is independent.
    auto window=gtk_widget_get_window(host->window);
    size.visible=host->requestedVisible&&gtk_widget_get_visible(host->window)&&gtk_widget_get_mapped(host->window)&&
        window&&!gdk_window_is_destroyed(window)&&!(gdk_window_get_state(window)&(GDK_WINDOW_STATE_ICONIFIED|GDK_WINDOW_STATE_WITHDRAWN));
    size.focused=host->focused;
#ifdef GDK_WINDOWING_X11
    if(GDK_IS_X11_DISPLAY(gtk_widget_get_display(host->window))){size.origin_known=gdk_window_get_origin(gtk_widget_get_window(host->window),&size.origin_x,&size.origin_y);}
#endif
}
void sizeChanged(GtkWidget *,GtkAllocation *,gpointer data){
    auto host=static_cast<nk_gtk_host *>(data);if(host->closed||!host->realized)return;
    nk_gtk_size size{};readSize(host,size);
    if(std::memcmp(&size,&host->lastSize,sizeof(size))!=0){host->lastSize=size;Event event;event.value.type=NK_GTK_EVENT_SIZE;host->enqueue(std::move(event));}
}
void scaleChanged(GObject *,GParamSpec *,gpointer data){sizeChanged(nullptr,nullptr,data);}
gboolean closeRequested(GtkWidget *,GdkEvent *,gpointer data){auto host=static_cast<nk_gtk_host *>(data);host->closeRequested=true;Event event;event.value.type=NK_GTK_EVENT_CLOSE;host->enqueue(std::move(event));return TRUE;}
gboolean windowFocus(GtkWidget *,GdkEventFocus *input,gpointer data){
    auto host=static_cast<nk_gtk_host *>(data);host->focused=input->in;
    Event event;event.value.type=NK_GTK_EVENT_FOCUS;event.value.flags=input->in?NK_GTK_FLAG_FOCUSED:0;host->enqueue(std::move(event));
    if(!input->in){host->keys.clear();host->contacts.clear();Event reset;reset.value.type=NK_GTK_EVENT_RESET;host->enqueue(std::move(reset));imeFocus(host,false);}
    else if(host->rendererFocused)imeFocus(host,true);return FALSE;
}
gboolean windowState(GtkWidget *,GdkEventWindowState *,gpointer data){
    sizeChanged(nullptr,nullptr,data);return FALSE;
}
gboolean rendererFocus(GtkWidget *,GdkEventFocus *input,gpointer data){
    auto host=static_cast<nk_gtk_host *>(data);host->rendererFocused=input->in;
    Event event;event.value.type=NK_GTK_EVENT_RENDERER_FOCUS;event.value.flags=input->in?NK_GTK_FLAG_FOCUSED:0;host->enqueue(std::move(event));imeFocus(host,input->in&&host->focused);return FALSE;
}
void lostRenderer(GtkWidget *,gpointer data){
    auto host=static_cast<nk_gtk_host *>(data);if(host->closed||!host->surfaceValid)return;
    host->surfaceValid=false;Event event;event.value.type=NK_GTK_EVENT_SURFACE_LOST;event.value.token=host->generation;event.value.error=NK_GTK_UNAVAILABLE;host->enqueue(std::move(event));
}
Event pointerBase(nk_gtk_host *host,GdkEvent *input){
    Event event;event.value.type=NK_GTK_EVENT_POINTER;event.value.time_ms=gdk_event_get_time(input);
    auto device=gdk_event_get_source_device(input);event.value.device=host->device(device);
    auto source=device?gdk_device_get_source(device):GDK_SOURCE_MOUSE;
    event.value.kind=(source==GDK_SOURCE_PEN||source==GDK_SOURCE_ERASER)?NK_GTK_PEN:NK_GTK_MOUSE;
    gdk_event_get_coords(input,&event.value.x,&event.value.y);GdkModifierType state{};gdk_event_get_state(input,&state);event.value.modifiers=modifiers(state);
    double pressure=0;gdk_event_get_axis(input,GDK_AXIS_PRESSURE,&pressure);event.value.pressure=pressure;return event;
}
gboolean pointerButton(GtkWidget *widget,GdkEventButton *input,gpointer data){
    auto host=static_cast<nk_gtk_host *>(data);if(gdk_event_get_pointer_emulated(reinterpret_cast<GdkEvent *>(input)))return TRUE;
    if(input->type!=GDK_BUTTON_PRESS&&input->type!=GDK_BUTTON_RELEASE)return TRUE;
    if(input->type==GDK_BUTTON_PRESS)gtk_widget_grab_focus(widget);
    auto event=pointerBase(host,reinterpret_cast<GdkEvent *>(input));event.value.action=input->type==GDK_BUTTON_PRESS?NK_GTK_DOWN:NK_GTK_UP;event.value.button=button(input->button);
    if(event.value.kind==NK_GTK_MOUSE)event.value.pressure=input->type==GDK_BUTTON_PRESS?1:0;host->enqueue(std::move(event));return TRUE;
}
gboolean pointerMotion(GtkWidget *,GdkEventMotion *input,gpointer data){
    if(gdk_event_get_pointer_emulated(reinterpret_cast<GdkEvent *>(input)))return TRUE;auto host=static_cast<nk_gtk_host *>(data);
    auto event=pointerBase(host,reinterpret_cast<GdkEvent *>(input));event.value.action=input->state&(GDK_BUTTON1_MASK|GDK_BUTTON2_MASK|GDK_BUTTON3_MASK)?NK_GTK_MOVE:NK_GTK_HOVER;
    host->enqueue(std::move(event));return TRUE;
}
gboolean pointerExit(GtkWidget *,GdkEventCrossing *input,gpointer data){auto host=static_cast<nk_gtk_host *>(data);auto event=pointerBase(host,reinterpret_cast<GdkEvent *>(input));event.value.action=NK_GTK_EXIT;host->enqueue(std::move(event));return FALSE;}
gboolean touch(GtkWidget *widget,GdkEventTouch *input,gpointer data){
    auto host=static_cast<nk_gtk_host *>(data);auto found=host->contacts.find(input->sequence);
    if(input->type==GDK_TOUCH_BEGIN){if(host->contacts.size()>=MaxContacts){host->reset(NK_GTK_TOO_LARGE);return TRUE;}host->contacts[input->sequence]=++host->nextContact;found=host->contacts.find(input->sequence);gtk_widget_grab_focus(widget);}
    if(found==host->contacts.end())return TRUE;
    auto event=pointerBase(host,reinterpret_cast<GdkEvent *>(input));event.value.kind=NK_GTK_TOUCH;event.value.contact=found->second;
    switch(input->type){case GDK_TOUCH_BEGIN:event.value.action=NK_GTK_DOWN;break;case GDK_TOUCH_UPDATE:event.value.action=NK_GTK_MOVE;break;case GDK_TOUCH_END:event.value.action=NK_GTK_UP;break;default:event.value.action=NK_GTK_CANCEL;}
    if(!event.value.pressure&&(input->type==GDK_TOUCH_BEGIN||input->type==GDK_TOUCH_UPDATE))event.value.pressure=1;
    if(input->type==GDK_TOUCH_END||input->type==GDK_TOUCH_CANCEL)host->contacts.erase(found);host->enqueue(std::move(event));return TRUE;
}
gboolean scroll(GtkWidget *,GdkEventScroll *input,gpointer data){
    auto host=static_cast<nk_gtk_host *>(data);auto event=pointerBase(host,reinterpret_cast<GdkEvent *>(input));event.value.type=NK_GTK_EVENT_SCROLL;
    if(input->direction==GDK_SCROLL_SMOOTH){event.value.flags|=NK_GTK_FLAG_SCROLL_SMOOTH;gdk_event_get_scroll_deltas(reinterpret_cast<GdkEvent *>(input),&event.value.dx,&event.value.dy);if(gdk_event_is_scroll_stop_event(reinterpret_cast<GdkEvent *>(input)))event.value.flags|=NK_GTK_FLAG_SCROLL_STOP;}
    else {if(input->direction==GDK_SCROLL_UP)event.value.dy=-1;if(input->direction==GDK_SCROLL_DOWN)event.value.dy=1;if(input->direction==GDK_SCROLL_LEFT)event.value.dx=-1;if(input->direction==GDK_SCROLL_RIGHT)event.value.dx=1;}
    host->enqueue(std::move(event));return TRUE;
}
gboolean keyboard(GtkWidget *,GdkEventKey *input,gpointer data){
    auto host=static_cast<nk_gtk_host *>(data);bool down=input->type==GDK_KEY_PRESS;
    if(!down){
        auto next=gdk_event_peek();bool repeat=next&&next->type==GDK_KEY_PRESS&&next->key.hardware_keycode==input->hardware_keycode&&next->key.time==input->time&&next->key.window==input->window;
        if(next)gdk_event_free(next);if(repeat)return TRUE;
    }
    Event event;event.value.type=NK_GTK_EVENT_KEY;event.value.action=down?NK_GTK_DOWN:NK_GTK_UP;event.value.keyval=input->keyval;
    event.value.hardware_keycode=input->hardware_keycode;event.value.time_ms=input->time;event.value.modifiers=modifiers(input->state);event.value.device=host->device(gdk_event_get_device(reinterpret_cast<GdkEvent *>(input)));
    if(down){if(!host->keys.insert(input->hardware_keycode).second)event.value.flags|=NK_GTK_FLAG_REPEAT;}else host->keys.erase(input->hardware_keycode);
    std::vector<Event> committed;host->transaction=&committed;
    bool consumed=host->ime&&host->ime->active&&gtk_im_context_filter_keypress(host->ime->context,input);
    host->transaction=nullptr;if(consumed)event.value.flags|=NK_GTK_FLAG_IME_CONSUMED;host->enqueue(std::move(event));
    for(auto &text:committed)host->enqueue(std::move(text));
    return TRUE; // GTK/WebKit receive keys via their own focused widgets, never this renderer handler.
}
void fileDrop(GtkWidget *,GdkDragContext *context,gint x,gint y,GtkSelectionData *selection,guint,guint time,gpointer data){
    auto host=static_cast<nk_gtk_host *>(data);int length=gtk_selection_data_get_length(selection);auto bytes=gtk_selection_data_get_data(selection);
    if(length>0&&bytes&&bytes[length-1]==0)--length;
    bool accepted=bytes&&length>0&&size_t(length)<=MaxText&&g_utf8_validate(reinterpret_cast<const char *>(bytes),length,nullptr)&&!std::memchr(bytes,0,size_t(length));
    if(accepted){Event event;event.value.type=NK_GTK_EVENT_DROP;event.value.x=x;event.value.y=y;event.value.time_ms=time;event.text.assign(reinterpret_cast<const char *>(bytes),size_t(length));accepted=host->enqueue(std::move(event));}
    gtk_drag_finish(context,accepted,FALSE,time);
}
void imeCommit(GtkIMContext *,const gchar *text,gpointer data){auto session=static_cast<ImeSession *>(data);if(!session->active||session->host->closed)return;Event event;event.value.type=NK_GTK_EVENT_TEXT;event.value.session=session->id;event.text=text?text:"";session->host->enqueue(std::move(event));}
void imePreedit(GtkIMContext *context,gpointer data){
    auto session=static_cast<ImeSession *>(data);if(!session->active||session->host->closed)return;
    gchar *text=nullptr;PangoAttrList *attributes=nullptr;gint caret=0;gtk_im_context_get_preedit_string(context,&text,&attributes,&caret);
    Event event;event.value.type=NK_GTK_EVENT_PREEDIT;event.value.session=session->id;event.value.caret=caret;event.text=text?text:"";
    g_free(text);if(attributes)pango_attr_list_unref(attributes);session->host->enqueue(std::move(event));
}
gboolean imeSurrounding(GtkIMContext *context,gpointer data){auto session=static_cast<ImeSession *>(data);if(!session->active||session->host->closed)return FALSE;gtk_im_context_set_surrounding(context,session->surrounding.c_str(),int(session->surrounding.size()),int(session->end));return TRUE;}
gboolean imeDelete(GtkIMContext *,gint offset,gint count,gpointer data){auto session=static_cast<ImeSession *>(data);if(!session->active||session->host->closed||count<0)return FALSE;Event event;event.value.type=NK_GTK_EVENT_DELETE_SURROUNDING;event.value.session=session->id;event.value.offset=offset;event.value.count=count;return session->host->enqueue(std::move(event));}
void overlayInputRegion(nk_gtk_host *host){
    if(!host->realized||!host->overlayWindow||gdk_window_is_destroyed(host->overlayWindow))return;
    auto region=cairo_region_create();auto children=gtk_container_get_children(GTK_CONTAINER(host->overlay));unsigned count=0;
    for(auto item=children;item&&count<256;item=item->next,++count){auto child=GTK_WIDGET(item->data);if(!gtk_widget_get_visible(child)||!gtk_widget_get_child_visible(child))continue;GtkAllocation allocation{};gtk_widget_get_allocation(child,&allocation);cairo_rectangle_int_t rectangle{allocation.x,allocation.y,allocation.width,allocation.height};cairo_region_union_rectangle(region,&rectangle);}
    g_list_free(children);gdk_window_input_shape_combine_region(host->overlayWindow,region,0,0);cairo_region_destroy(region);
}
int initialize(){
    std::lock_guard<std::mutex> guard(initialization);
    if(gtkThread&&gtkThread!=g_thread_self())return fail(NK_GTK_WRONG_THREAD,"GTK was initialized on another thread");
    gtkThread=g_thread_self();if(!gtk_init_check(nullptr,nullptr))return fail(NK_GTK_UNAVAILABLE,"GTK cannot connect to a display");return NK_GTK_OK;
}
int prerequisites(uint32_t &kind){
    int initialized=initialize();if(initialized!=NK_GTK_OK)return initialized;auto display=gdk_display_get_default();kind=0;
#ifdef GDK_WINDOWING_X11
    if(GDK_IS_X11_DISPLAY(display)){kind=NK_GTK_SURFACE_X11;if(!gdk_screen_is_composited(gdk_display_get_default_screen(display)))return fail(NK_GTK_UNAVAILABLE,"GTK native overlays require an X11 compositor");}
#endif
#ifdef GDK_WINDOWING_WAYLAND
    if(GDK_IS_WAYLAND_DISPLAY(display))kind=NK_GTK_SURFACE_WAYLAND;
#endif
    if(!kind)return fail(NK_GTK_UNAVAILABLE,"GTK display is neither native X11 nor Wayland");
    if(!gdk_screen_get_rgba_visual(gdk_display_get_default_screen(display)))return fail(NK_GTK_UNAVAILABLE,"GTK display has no alpha visual for the WebKit overlay");
    if(webkit_get_major_version()<2||!webkit_web_view_get_type())return fail(NK_GTK_UNAVAILABLE,"WebKitGTK is unavailable");return NK_GTK_OK;
}
void connectHost(nk_gtk_host *host){
    auto widget=host->renderer;gtk_widget_add_events(widget,GDK_BUTTON_PRESS_MASK|GDK_BUTTON_RELEASE_MASK|GDK_POINTER_MOTION_MASK|GDK_LEAVE_NOTIFY_MASK|GDK_SCROLL_MASK|GDK_SMOOTH_SCROLL_MASK|GDK_KEY_PRESS_MASK|GDK_KEY_RELEASE_MASK|GDK_FOCUS_CHANGE_MASK|GDK_TOUCH_MASK);
    g_signal_connect(widget,"button-press-event",G_CALLBACK(pointerButton),host);g_signal_connect(widget,"button-release-event",G_CALLBACK(pointerButton),host);
    g_signal_connect(widget,"motion-notify-event",G_CALLBACK(pointerMotion),host);g_signal_connect(widget,"leave-notify-event",G_CALLBACK(pointerExit),host);
    g_signal_connect(widget,"touch-event",G_CALLBACK(touch),host);g_signal_connect(widget,"scroll-event",G_CALLBACK(scroll),host);
    g_signal_connect(widget,"key-press-event",G_CALLBACK(keyboard),host);g_signal_connect(widget,"key-release-event",G_CALLBACK(keyboard),host);
    g_signal_connect(widget,"focus-in-event",G_CALLBACK(rendererFocus),host);g_signal_connect(widget,"focus-out-event",G_CALLBACK(rendererFocus),host);
    GtkTargetEntry dropTarget{const_cast<gchar *>("text/uri-list"),0,0};
    gtk_drag_dest_set(widget,GTK_DEST_DEFAULT_ALL,&dropTarget,1,GDK_ACTION_COPY);g_signal_connect(widget,"drag-data-received",G_CALLBACK(fileDrop),host);
    g_signal_connect(widget,"size-allocate",G_CALLBACK(sizeChanged),host);g_signal_connect(widget,"notify::scale-factor",G_CALLBACK(scaleChanged),host);g_signal_connect(widget,"unrealize",G_CALLBACK(lostRenderer),host);
    gtk_widget_add_events(host->window,GDK_FOCUS_CHANGE_MASK);g_signal_connect(host->window,"focus-in-event",G_CALLBACK(windowFocus),host);g_signal_connect(host->window,"focus-out-event",G_CALLBACK(windowFocus),host);
    g_signal_connect(host->window,"delete-event",G_CALLBACK(closeRequested),host);g_signal_connect(host->window,"window-state-event",G_CALLBACK(windowState),host);
}
int nativeHandles(nk_gtk_host *host,nk_gtk_surface &result){
    if(!host->surfaceValid||!host->rendererWindow||gdk_window_is_destroyed(host->rendererWindow))return fail(NK_GTK_NOT_READY,"GTK renderer child has not been realized");
    result.kind=host->surfaceKind;result.generation=host->generation;
#ifdef GDK_WINDOWING_X11
    if(result.kind==NK_GTK_SURFACE_X11){result.display=reinterpret_cast<uintptr_t>(gdk_x11_display_get_xdisplay(gtk_widget_get_display(host->window)));result.window=uintptr_t(gdk_x11_window_get_xid(host->rendererWindow));}
#endif
#ifdef GDK_WINDOWING_WAYLAND
    if(result.kind==NK_GTK_SURFACE_WAYLAND){result.display=reinterpret_cast<uintptr_t>(gdk_wayland_display_get_wl_display(gtk_widget_get_display(host->window)));result.window=reinterpret_cast<uintptr_t>(gdk_wayland_window_get_wl_surface(host->rendererWindow));}
#endif
    if(!result.display||!result.window)return fail(NK_GTK_NOT_READY,"GTK renderer has no native display/child surface yet");return NK_GTK_OK;
}
#ifdef GDK_WINDOWING_WAYLAND
void parentExported(GdkWindow *,const char *handle,gpointer data){
    auto gate=*static_cast<std::shared_ptr<CallbackGate> *>(data);auto host=gate->host;if(!host||host->closed)return;
    host->portalParent=handle?std::string("wayland:")+handle:"";auto requests=std::move(host->parentRequests);host->parentRequests.clear();
    for(auto token:requests){Event event;event.value.type=NK_GTK_EVENT_PARENT_HANDLE;event.value.token=token;event.text=host->portalParent;if(event.text.empty())event.value.error=NK_GTK_UNAVAILABLE;host->enqueue(std::move(event));}
}
void parentExportReleased(gpointer data){delete static_cast<std::shared_ptr<CallbackGate> *>(data);}
#endif
struct ClipboardCall{std::shared_ptr<CallbackGate> gate;uint64_t token;};
void clipboardResult(GtkClipboard *,const gchar *text,gpointer data){
    std::unique_ptr<ClipboardCall> call(static_cast<ClipboardCall *>(data));auto gate=call->gate;
    if(gate->host&&!gate->host->closed){Event event;event.value.type=NK_GTK_EVENT_CLIPBOARD;event.value.token=call->token;
        if(!text)event.value.error=NK_GTK_UNAVAILABLE;else if(std::strlen(text)>MaxText)event.value.error=NK_GTK_TOO_LARGE;else event.text=text;
        gate->host->enqueue(std::move(event));}
    --gate->pending;
}
}

extern "C" {
uint32_t nk_gtk_host_abi_version(){return 1;}
const char *nk_gtk_host_last_error(){return errorText.c_str();}
nk_gtk_host *nk_gtk_host_create(const char *title,int width,int height,int visible){
    uint32_t kind=0;if(prerequisites(kind)!=NK_GTK_OK)return nullptr;
    if(width<1||height<1||width>16384||height>16384){fail(NK_GTK_INVALID,"Invalid GTK client size");return nullptr;}
    auto host=new nk_gtk_host;host->gate->host=host;host->surfaceKind=kind;host->requestedVisible=visible;
    host->window=gtk_window_new(GTK_WINDOW_TOPLEVEL);g_object_ref_sink(host->window);
    gtk_window_set_title(GTK_WINDOW(host->window),title?title:"");gtk_window_set_default_size(GTK_WINDOW(host->window),width,height);
    auto visual=gdk_screen_get_rgba_visual(gtk_widget_get_screen(host->window));gtk_widget_set_visual(host->window,visual);
    host->stack=gtk_overlay_new();host->renderer=GTK_WIDGET(g_object_new(nk_renderer_get_type(),nullptr));host->overlay=GTK_WIDGET(g_object_new(nk_overlay_get_type(),nullptr));
    gtk_widget_set_visual(host->renderer,visual);gtk_widget_set_visual(host->overlay,visual);g_object_set_data(G_OBJECT(host->renderer),"nativekit-host",host);g_object_set_data(G_OBJECT(host->overlay),"nativekit-host",host);
    gtk_container_add(GTK_CONTAINER(host->window),host->stack);gtk_container_add(GTK_CONTAINER(host->stack),host->renderer);
    gtk_overlay_add_overlay(GTK_OVERLAY(host->stack),host->overlay);gtk_overlay_set_overlay_pass_through(GTK_OVERLAY(host->stack),host->overlay,FALSE);
    connectHost(host);return host;
}
int nk_gtk_host_realize(nk_gtk_host *host){
    if(!host)return NK_GTK_INVALID;int status=host->check();if(status)return status;if(host->realized)return host->surfaceValid?NK_GTK_OK:NK_GTK_UNAVAILABLE;
    if(host->realizationAttempted)return fail(NK_GTK_UNAVAILABLE,"GTK native realization previously failed");host->realizationAttempted=true;
    gtk_widget_realize(host->window);gtk_widget_realize(host->stack);gtk_widget_realize(host->renderer);gtk_widget_realize(host->overlay);
    gtk_widget_show_all(host->window);host->rendererWindow=gtk_widget_get_window(host->renderer);host->overlayWindow=gtk_widget_get_window(host->overlay);
    auto parent=gtk_widget_get_window(host->window);
    if(host->rendererWindow)g_object_ref(host->rendererWindow);if(host->overlayWindow)g_object_ref(host->overlayWindow);
    host->parentWindow=parent;if(parent)g_object_ref(parent);
    if(!host->rendererWindow||!host->overlayWindow||host->rendererWindow==parent||host->overlayWindow==parent||host->rendererWindow==host->overlayWindow||
        !gdk_window_ensure_native(host->rendererWindow)||!gdk_window_ensure_native(host->overlayWindow))return fail(NK_GTK_UNAVAILABLE,"GTK did not create distinct native renderer and overlay children");
    host->realized=true;host->surfaceValid=true;
    gdk_window_set_opaque_region(host->overlayWindow,nullptr);
#ifdef GDK_WINDOWING_X11
    if(host->surfaceKind==NK_GTK_SURFACE_X11)gdk_window_raise(host->overlayWindow);
#endif
#ifdef GDK_WINDOWING_WAYLAND
    if(host->surfaceKind==NK_GTK_SURFACE_WAYLAND){
        auto render=gdk_wayland_window_get_wl_surface(host->rendererWindow);auto overlay=gdk_wayland_window_get_wl_surface(host->overlayWindow);auto top=gdk_wayland_window_get_wl_surface(parent);
        if(!render||!overlay||!top||render==top||overlay==top||render==overlay){host->surfaceValid=false;return fail(NK_GTK_UNAVAILABLE,"GTK Wayland native child surfaces are not distinct");}
        gdk_wayland_window_add_frame_callback_surface(parent,render);gdk_wayland_window_add_frame_callback_surface(parent,overlay);
        host->rendererNative=reinterpret_cast<uintptr_t>(render);host->overlayNative=reinterpret_cast<uintptr_t>(overlay);host->frameSurfacesRegistered=true;
    }
#endif
    overlayInputRegion(host);readSize(host,host->lastSize);gtk_widget_grab_focus(host->renderer);
    if(!host->requestedVisible)gtk_window_iconify(GTK_WINDOW(host->window));
    nk_gtk_surface result{};int nativeStatus=nativeHandles(host,result);if(nativeStatus!=0)host->surfaceValid=false;return nativeStatus;
}
int nk_gtk_host_probe(nk_gtk_probe *result){
    if(!result)return NK_GTK_INVALID;*result={};result->abi_version=1;uint32_t kind=0;int status=prerequisites(kind);if(status)return status;
    result->surface_kind=kind;result->gtk_ready=1;result->webkit_ready=1;result->rgba_visual=1;
    auto host=nk_gtk_host_create("",1,1,0);if(!host)return NK_GTK_UNAVAILABLE;host->probing=true;
    gtk_window_set_skip_taskbar_hint(GTK_WINDOW(host->window),TRUE);gtk_window_set_skip_pager_hint(GTK_WINDOW(host->window),TRUE);gtk_window_set_accept_focus(GTK_WINDOW(host->window),FALSE);gtk_window_set_focus_on_map(GTK_WINDOW(host->window),FALSE);gtk_window_set_decorated(GTK_WINDOW(host->window),FALSE);gtk_widget_set_opacity(host->window,0);
    status=nk_gtk_host_realize(host);result->renderer_native=status==0;result->overlay_native=status==0;
    auto saved=errorText;nk_gtk_host_close(host);nk_gtk_host_unref(host);errorText=saved;return status;
}
uintptr_t nk_gtk_host_webview_container(nk_gtk_host *host){if(!host||host->check()!=0||!host->realized||!host->surfaceValid)return 0;return reinterpret_cast<uintptr_t>(host->overlay);}
void nk_gtk_host_overlay_changed(uintptr_t fixed){
    if(!fixed)return;auto host=static_cast<nk_gtk_host *>(g_object_get_data(G_OBJECT(fixed),"nativekit-host"));
    if(host&&host->check()==0)overlayInputRegion(host);
}
int nk_gtk_host_renderer_acquire(nk_gtk_host *host,nk_gtk_surface *result){if(!host||!result)return NK_GTK_INVALID;int status=host->check();if(status)return status;*result={};status=nativeHandles(host,*result);if(!status)++host->leases;return status;}
int nk_gtk_host_renderer_release(nk_gtk_host *host,uint64_t generation){if(!host)return NK_GTK_INVALID;int status=host->check();if(status)return status;if(!host->leases||generation!=host->generation)return fail(NK_GTK_INVALID,"Invalid GTK renderer surface lease");--host->leases;return NK_GTK_OK;}
int nk_gtk_host_size(nk_gtk_host *host,nk_gtk_size *result){if(!host||!result)return NK_GTK_INVALID;int status=host->check();if(status)return status;if(!host->realized)return NK_GTK_NOT_READY;*result={};readSize(host,*result);return NK_GTK_OK;}
int nk_gtk_host_poll(nk_gtk_host *host,nk_gtk_event *result){
    if(!host||!result)return NK_GTK_INVALID;int status=host->check(true);if(status)return status;*result={};if(host->closed)return 0;
    if(host->events.empty()){if(host->wake.exchange(false)){result->type=NK_GTK_EVENT_WAKE;return 1;}return 0;}auto event=std::move(host->events.front());host->events.pop_front();host->queuedText-=event.text.size();*result=event.value;
    if(!event.text.empty()){result->text=static_cast<char *>(g_malloc(event.text.size()+1));std::memcpy(result->text,event.text.c_str(),event.text.size()+1);result->text_length=uint32_t(event.text.size());}return 1;
}
void nk_gtk_event_clear(nk_gtk_event *event){if(!event)return;g_free(event->text);*event={};}
int nk_gtk_host_pump(nk_gtk_host *host){
    if(!host)return NK_GTK_INVALID;int status=host->check(true);if(status)return status;int count=0;while(count<64&&g_main_context_pending(host->context)){g_main_context_iteration(host->context,FALSE);++count;}
    if(!host->closed&&host->realized){overlayInputRegion(host);sizeChanged(nullptr,nullptr,host);
#ifdef GDK_WINDOWING_WAYLAND
        if(host->surfaceKind==NK_GTK_SURFACE_WAYLAND&&host->surfaceValid){auto surface=gdk_wayland_window_get_wl_surface(host->rendererWindow);if(surface)wl_surface_commit(surface);}
#endif
        gdk_display_flush(gtk_widget_get_display(host->window));}
    return count;
}
int nk_gtk_host_set_title(nk_gtk_host *host,const char *title){if(!host)return NK_GTK_INVALID;int status=host->check();if(status)return status;gtk_window_set_title(GTK_WINDOW(host->window),title?title:"");return 0;}
int nk_gtk_host_set_visible(nk_gtk_host *host,int visible){if(!host)return NK_GTK_INVALID;int status=host->check();if(status)return status;host->requestedVisible=visible;if(host->realized){if(visible){gtk_window_deiconify(GTK_WINDOW(host->window));gtk_window_present(GTK_WINDOW(host->window));}else gtk_window_iconify(GTK_WINDOW(host->window));}return 0;}
int nk_gtk_host_set_fullscreen(nk_gtk_host *host,int fullscreen){if(!host)return NK_GTK_INVALID;int status=host->check();if(status)return status;if(fullscreen)gtk_window_fullscreen(GTK_WINDOW(host->window));else gtk_window_unfullscreen(GTK_WINDOW(host->window));return 0;}
int nk_gtk_host_set_cursor(nk_gtk_host *host,const char *name){if(!host)return NK_GTK_INVALID;int status=host->check();if(status)return status;if(!host->rendererWindow)return NK_GTK_NOT_READY;auto cursor=name?gdk_cursor_new_from_name(gtk_widget_get_display(host->window),name):nullptr;gdk_window_set_cursor(host->rendererWindow,cursor);if(cursor)g_object_unref(cursor);return 0;}
int nk_gtk_host_focus_renderer(nk_gtk_host *host){if(!host)return NK_GTK_INVALID;int status=host->check();if(status)return status;gtk_widget_grab_focus(host->renderer);return 0;}
uint64_t nk_gtk_host_ime_start(nk_gtk_host *host,int purpose,uint32_t hints){
    if(!host||host->check()!=0||!host->realized)return 0;stopIme(host);if(host->nextIme==UINT64_MAX)return 0;
    auto session=std::make_unique<ImeSession>();session->host=host;session->id=++host->nextIme;session->context=gtk_im_multicontext_new();
    GtkInputPurpose input=GTK_INPUT_PURPOSE_FREE_FORM;switch(purpose){case NK_GTK_IME_PASSWORD:input=GTK_INPUT_PURPOSE_PASSWORD;break;case NK_GTK_IME_EMAIL:input=GTK_INPUT_PURPOSE_EMAIL;break;case NK_GTK_IME_URL:input=GTK_INPUT_PURPOSE_URL;break;case NK_GTK_IME_PHONE:input=GTK_INPUT_PURPOSE_PHONE;break;case NK_GTK_IME_NUMBER:input=GTK_INPUT_PURPOSE_NUMBER;break;case NK_GTK_IME_PIN:input=GTK_INPUT_PURPOSE_PIN;break;}
    guint flags=(hints&NK_GTK_IME_SPELLCHECK?GTK_INPUT_HINT_SPELLCHECK:GTK_INPUT_HINT_NO_SPELLCHECK)|(hints&NK_GTK_IME_UPPERCASE?GTK_INPUT_HINT_UPPERCASE_CHARS:0)|(hints&NK_GTK_IME_SENTENCES?GTK_INPUT_HINT_UPPERCASE_SENTENCES:0);
    if(purpose==NK_GTK_IME_PASSWORD||purpose==NK_GTK_IME_PIN||(hints&NK_GTK_IME_NO_PREDICTION)){
        flags&=~(GTK_INPUT_HINT_SPELLCHECK|GTK_INPUT_HINT_WORD_COMPLETION);flags|=GTK_INPUT_HINT_NO_SPELLCHECK|GTK_INPUT_HINT_NO_EMOJI;
    }
    g_object_set(session->context,"input-purpose",input,"input-hints",flags,nullptr);gtk_im_context_set_client_window(session->context,host->rendererWindow);gtk_im_context_set_use_preedit(session->context,TRUE);
    g_signal_connect(session->context,"commit",G_CALLBACK(imeCommit),session.get());g_signal_connect(session->context,"preedit-changed",G_CALLBACK(imePreedit),session.get());g_signal_connect(session->context,"retrieve-surrounding",G_CALLBACK(imeSurrounding),session.get());g_signal_connect(session->context,"delete-surrounding",G_CALLBACK(imeDelete),session.get());
    auto id=session->id;host->ime=std::move(session);if(host->focused&&host->rendererFocused)imeFocus(host,true);return id;
}
int nk_gtk_host_ime_stop(nk_gtk_host *host,uint64_t session){if(!host)return NK_GTK_INVALID;int status=host->check();if(status)return status;if(host->ime&&host->ime->id==session)stopIme(host);return 0;}
int nk_gtk_host_ime_reset(nk_gtk_host *host,uint64_t session){if(!host)return NK_GTK_INVALID;int status=host->check();if(status)return status;if(!host->ime||host->ime->id!=session)return NK_GTK_INVALID;gtk_im_context_reset(host->ime->context);return 0;}
int nk_gtk_host_ime_caret(nk_gtk_host *host,uint64_t session,double x,double y,double width,double height){
    if(!host)return NK_GTK_INVALID;int status=host->check();if(status)return status;if(!host->ime||host->ime->id!=session||!std::isfinite(x)||!std::isfinite(y)||!std::isfinite(width)||!std::isfinite(height)||width<0||height<0||std::abs(x)>1e7||std::abs(y)>1e7||width>1e7||height>1e7)return NK_GTK_INVALID;
    GdkRectangle area{int(x),int(y),std::max(1,int(width)),std::max(1,int(height))};gtk_im_context_set_cursor_location(host->ime->context,&area);return 0;
}
int nk_gtk_host_ime_surrounding(nk_gtk_host *host,uint64_t session,const char *text,uint32_t length,uint32_t start,uint32_t end){
    if(!host)return NK_GTK_INVALID;int status=host->check();if(status)return status;if(!host->ime||host->ime->id!=session||!validText(text,length,MaxQueuedText)||start>length||end>length||
        (start<length&&(static_cast<unsigned char>(text[start])&0xc0)==0x80)||(end<length&&(static_cast<unsigned char>(text[end])&0xc0)==0x80))return NK_GTK_INVALID;
    host->ime->surrounding.assign(text?text:"",length);host->ime->start=start;host->ime->end=end;return 0;
}
int nk_gtk_host_clipboard_set(nk_gtk_host *host,const char *text,uint32_t length,int primary){if(!host)return NK_GTK_INVALID;int status=host->check();if(status)return status;if(!validText(text,length,MaxText))return NK_GTK_INVALID;auto clipboard=gtk_clipboard_get_for_display(gtk_widget_get_display(host->window),primary?GDK_SELECTION_PRIMARY:GDK_SELECTION_CLIPBOARD);gtk_clipboard_set_text(clipboard,text?text:"",int(length));return 0;}
int nk_gtk_host_clipboard_request(nk_gtk_host *host,uint64_t token,int primary){if(!host)return NK_GTK_INVALID;int status=host->check();if(status)return status;if(host->gate->pending>=16)return NK_GTK_BUSY;++host->gate->pending;auto call=new ClipboardCall{host->gate,token};auto clipboard=gtk_clipboard_get_for_display(gtk_widget_get_display(host->window),primary?GDK_SELECTION_PRIMARY:GDK_SELECTION_CLIPBOARD);gtk_clipboard_request_text(clipboard,clipboardResult,call);return 0;}
int nk_gtk_host_parent_request(nk_gtk_host *host,uint64_t token){
    if(!host)return NK_GTK_INVALID;int status=host->check();if(status)return status;if(!host->realized||!host->parentWindow)return NK_GTK_NOT_READY;
#ifdef GDK_WINDOWING_X11
    if(host->surfaceKind==NK_GTK_SURFACE_X11){char handle[64];std::snprintf(handle,sizeof(handle),"x11:%lx",static_cast<unsigned long>(gdk_x11_window_get_xid(host->parentWindow)));host->portalParent=handle;}
#endif
    if(!host->portalParent.empty()){Event event;event.value.type=NK_GTK_EVENT_PARENT_HANDLE;event.value.token=token;event.text=host->portalParent;return host->enqueue(std::move(event))?0:NK_GTK_TOO_LARGE;}
#ifdef GDK_WINDOWING_WAYLAND
    if(host->surfaceKind==NK_GTK_SURFACE_WAYLAND){
        if(host->parentRequests.size()>=16)return NK_GTK_BUSY;host->parentRequests.push_back(token);
        if(!host->parentExported){auto gate=new std::shared_ptr<CallbackGate>(host->gate);
            if(!gdk_wayland_window_export_handle(host->parentWindow,parentExported,gate,parentExportReleased)){delete gate;host->parentRequests.clear();return fail(NK_GTK_UNAVAILABLE,"Wayland compositor cannot export a portal parent handle");}
            host->parentExported=true;
        }return 0;
    }
#endif
    return NK_GTK_UNAVAILABLE;
}
void nk_gtk_host_ref(nk_gtk_host *host){if(host)++host->references;}
void nk_gtk_host_unref(nk_gtk_host *host){if(!host)return;if(--host->references==0){if(!host->closed||host->gate->pending){host->references=1;g_warning("NativeKit GTK host must close and drain before final unref");return;}delete host;}}
void nk_gtk_host_wake(nk_gtk_host *host){if(!host||host->closed)return;host->wake=true;g_main_context_wakeup(host->context);}
int nk_gtk_host_close(nk_gtk_host *host){
    if(!host)return NK_GTK_INVALID;int status=host->check(true);if(status)return status;if(host->closed)return 0;
    if(host->leases)return fail(NK_GTK_BUSY,"Detach and release the GPU renderer before closing GTK host");
    auto children=gtk_container_get_children(GTK_CONTAINER(host->overlay));bool hasChildren=children!=nullptr;g_list_free(children);if(hasChildren)return fail(NK_GTK_BUSY,"Close and join all WebKit children before closing GTK host");
    stopIme(host);host->closed=true;host->wake=false;host->gate->host=nullptr;host->events.clear();host->queuedText=0;host->keys.clear();host->contacts.clear();host->devices.clear();
    g_signal_handlers_disconnect_by_data(host->renderer,host);g_signal_handlers_disconnect_by_data(host->window,host);g_object_set_data(G_OBJECT(host->renderer),"nativekit-host",nullptr);g_object_set_data(G_OBJECT(host->overlay),"nativekit-host",nullptr);
#ifdef GDK_WINDOWING_WAYLAND
    if(host->parentExported&&!gdk_window_is_destroyed(host->parentWindow)){gdk_wayland_window_unexport_handle(host->parentWindow);host->parentExported=false;}
    host->parentRequests.clear();host->portalParent.clear();
    if(host->frameSurfacesRegistered&&host->parentWindow&&!gdk_window_is_destroyed(host->parentWindow)){
        gdk_wayland_window_remove_frame_callback_surface(host->parentWindow,reinterpret_cast<wl_surface *>(host->rendererNative));
        gdk_wayland_window_remove_frame_callback_surface(host->parentWindow,reinterpret_cast<wl_surface *>(host->overlayNative));host->frameSurfacesRegistered=false;
    }
#endif
    if(host->rendererWindow&&!gdk_window_is_destroyed(host->rendererWindow))gdk_window_set_invalidate_handler(host->rendererWindow,nullptr);
    host->surfaceValid=false;gtk_widget_destroy(host->window);g_object_unref(host->window);
    if(host->rendererWindow)g_object_unref(host->rendererWindow);if(host->overlayWindow)g_object_unref(host->overlayWindow);if(host->parentWindow)g_object_unref(host->parentWindow);
    host->window=host->stack=host->renderer=host->overlay=nullptr;host->rendererWindow=host->overlayWindow=host->parentWindow=nullptr;return 0;
}
int nk_gtk_host_finished(nk_gtk_host *host){if(!host)return 1;if(host->check(true)!=0)return 0;return host->closed&&host->gate->pending==0;}
}
