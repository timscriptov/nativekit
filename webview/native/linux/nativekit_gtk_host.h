#ifndef NATIVEKIT_GTK_HOST_H
#define NATIVEKIT_GTK_HOST_H
#include <stdint.h>
#include <stddef.h>
#ifndef NATIVEKIT_WEBVIEW_EXPORT
# if defined(_WIN32)
#  if defined(NATIVEKIT_WEBVIEW_BUILD)
#   define NATIVEKIT_WEBVIEW_EXPORT __declspec(dllexport)
#  else
#   define NATIVEKIT_WEBVIEW_EXPORT __declspec(dllimport)
#  endif
# else
#  define NATIVEKIT_WEBVIEW_EXPORT __attribute__((visibility("default")))
# endif
#endif
#ifdef __cplusplus
extern "C" {
#endif

typedef struct nk_gtk_host nk_gtk_host;
enum { NK_GTK_OK=0, NK_GTK_UNAVAILABLE=-1, NK_GTK_WRONG_THREAD=-2, NK_GTK_INVALID=-3,
    NK_GTK_BUSY=-4, NK_GTK_TOO_LARGE=-5, NK_GTK_CLOSED=-6, NK_GTK_NOT_READY=-7 };
enum { NK_GTK_SURFACE_X11=1, NK_GTK_SURFACE_WAYLAND=2 };
enum { NK_GTK_EVENT_CLOSE=1, NK_GTK_EVENT_SIZE=2, NK_GTK_EVENT_FOCUS=3,
    NK_GTK_EVENT_POINTER=4, NK_GTK_EVENT_SCROLL=5, NK_GTK_EVENT_KEY=6,
    NK_GTK_EVENT_TEXT=7, NK_GTK_EVENT_PREEDIT=8, NK_GTK_EVENT_DELETE_SURROUNDING=9,
    NK_GTK_EVENT_CLIPBOARD=10, NK_GTK_EVENT_EXPOSE=11, NK_GTK_EVENT_RESET=12,
    NK_GTK_EVENT_SURFACE_LOST=13, NK_GTK_EVENT_RENDERER_FOCUS=14, NK_GTK_EVENT_DROP=15, NK_GTK_EVENT_WAKE=16, NK_GTK_EVENT_PARENT_HANDLE=17 };
enum { NK_GTK_DOWN=1, NK_GTK_MOVE=2, NK_GTK_UP=3, NK_GTK_CANCEL=4, NK_GTK_HOVER=5, NK_GTK_EXIT=6 };
enum { NK_GTK_MOUSE=1, NK_GTK_TOUCH=2, NK_GTK_PEN=3 };
enum { NK_GTK_SHIFT=1, NK_GTK_CONTROL=2, NK_GTK_ALT=4, NK_GTK_META=8, NK_GTK_CAPS=16, NK_GTK_NUM=32, NK_GTK_ALTGR=64 };
enum { NK_GTK_FLAG_REPEAT=1, NK_GTK_FLAG_IME_CONSUMED=2, NK_GTK_FLAG_SCROLL_SMOOTH=4,
    NK_GTK_FLAG_SCROLL_STOP=8, NK_GTK_FLAG_FOCUSED=16, NK_GTK_FLAG_VISIBLE=32 };
enum { NK_GTK_IME_TEXT=0, NK_GTK_IME_PASSWORD=1, NK_GTK_IME_EMAIL=2, NK_GTK_IME_URL=3,
    NK_GTK_IME_PHONE=4, NK_GTK_IME_NUMBER=5, NK_GTK_IME_PIN=6 };
enum { NK_GTK_IME_SPELLCHECK=1, NK_GTK_IME_UPPERCASE=2, NK_GTK_IME_SENTENCES=4, NK_GTK_IME_NO_PREDICTION=8 };

typedef struct nk_gtk_size {
    int logical_width, logical_height, drawable_width, drawable_height, scale;
    int origin_x, origin_y, origin_known;
    int visible, focused;
} nk_gtk_size;
typedef struct nk_gtk_surface {
    uint32_t kind;
    uintptr_t display, window; /* Display* or wl_display*, and XID or wl_surface*. */
    uint64_t generation;
} nk_gtk_surface;
typedef struct nk_gtk_probe {
    uint32_t abi_version, surface_kind;
    int gtk_ready, webkit_ready, rgba_visual, renderer_native, overlay_native;
} nk_gtk_probe;
/* Poll returns an owned UTF-8 payload. Always call nk_gtk_event_clear after copying it.
 * Pointer/scroll coordinates are logical pixels relative to the renderer client origin.
 * GDK smooth deltas retain device scroll units; discrete deltas are wheel-line units.
 * Preedit caret and delete offsets/count are Unicode code points; surrounding selection is UTF-8 bytes.
 * Events originate only from the renderer widget, except window lifecycle and clipboard events.
 */
typedef struct nk_gtk_event {
    uint32_t type, action, kind, button, modifiers, flags;
    uint32_t keyval, hardware_keycode, time_ms;
    uint64_t device, contact, session, token;
    double x,y,dx,dy,pressure;
    int32_t caret, offset, count, error;
    char *text;
    uint32_t text_length;
} nk_gtk_event;

NATIVEKIT_WEBVIEW_EXPORT uint32_t nk_gtk_host_abi_version(void);
NATIVEKIT_WEBVIEW_EXPORT const char *nk_gtk_host_last_error(void);
/* Probe creates no application/scene/renderer resources. It verifies a private hidden native window. */
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_probe(nk_gtk_probe *result);
NATIVEKIT_WEBVIEW_EXPORT nk_gtk_host *nk_gtk_host_create(const char *title,int width,int height,int initially_visible);
/* Realization is explicit. Invisible realized windows are iconified, preserving native child handles. */
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_realize(nk_gtk_host *host);
NATIVEKIT_WEBVIEW_EXPORT uintptr_t nk_gtk_host_webview_container(nk_gtk_host *host); /* GtkFixed* */
/* Engine-internal: immediately refresh overlay input clipping after WebKit layout/visibility. */
NATIVEKIT_WEBVIEW_EXPORT void nk_gtk_host_overlay_changed(uintptr_t fixed);
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_renderer_acquire(nk_gtk_host *host,nk_gtk_surface *result);
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_renderer_release(nk_gtk_host *host,uint64_t generation);
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_size(nk_gtk_host *host,nk_gtk_size *result);
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_poll(nk_gtk_host *host,nk_gtk_event *result);
NATIVEKIT_WEBVIEW_EXPORT void nk_gtk_event_clear(nk_gtk_event *event);
/* pump is nonblocking and capped at 64 main-context iterations. */
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_pump(nk_gtk_host *host);
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_set_title(nk_gtk_host *host,const char *title);
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_set_visible(nk_gtk_host *host,int visible);
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_set_fullscreen(nk_gtk_host *host,int fullscreen);
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_set_cursor(nk_gtk_host *host,const char *gdk_name); /* NULL restores default */
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_focus_renderer(nk_gtk_host *host);

NATIVEKIT_WEBVIEW_EXPORT uint64_t nk_gtk_host_ime_start(nk_gtk_host *host,int purpose,uint32_t hints);
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_ime_stop(nk_gtk_host *host,uint64_t session);
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_ime_reset(nk_gtk_host *host,uint64_t session);
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_ime_caret(nk_gtk_host *host,uint64_t session,double x,double y,double width,double height);
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_ime_surrounding(nk_gtk_host *host,uint64_t session,const char *text,uint32_t length,uint32_t selection_start,uint32_t selection_end);
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_clipboard_set(nk_gtk_host *host,const char *text,uint32_t length,int primary);
/* Asynchronous; CLIPBOARD event uses caller token, owned payload, error=0 on success. */
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_clipboard_request(nk_gtk_host *host,uint64_t token,int primary);
/* PARENT_HANDLE event: real top-level portal parent; Wayland export remains valid until close. */
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_parent_request(nk_gtk_host *host,uint64_t token);

/* wake/ref/unref are the only cross-thread calls. Hold a ref until a concurrent wake has returned. */
NATIVEKIT_WEBVIEW_EXPORT void nk_gtk_host_ref(nk_gtk_host *host);
NATIVEKIT_WEBVIEW_EXPORT void nk_gtk_host_unref(nk_gtk_host *host); /* Last ref requires successful close + finished. */
NATIVEKIT_WEBVIEW_EXPORT void nk_gtk_host_wake(nk_gtk_host *host);
/* Close fails BUSY while renderer leases or WebKit children remain. Releases callbacks before GTK teardown. */
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_close(nk_gtk_host *host);
NATIVEKIT_WEBVIEW_EXPORT int nk_gtk_host_finished(nk_gtk_host *host); /* Closed + all pending clipboard callbacks drained. */
#ifdef __cplusplus
}
#endif
#endif
