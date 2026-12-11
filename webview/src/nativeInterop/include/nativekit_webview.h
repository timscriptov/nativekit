#ifndef NATIVEKIT_WEBVIEW_H
#define NATIVEKIT_WEBVIEW_H
#include <stdint.h>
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
/* All calls and callbacks run on the creating UI thread. Strings live through the callback only.
 * destroy clears callback/userdata gates synchronously, including asynchronous engine completions.
 * pump processes pending OS web events without blocking. Never call it after destroy.
 */
typedef struct nk_webview nk_webview;
typedef int (*nk_webview_navigation)(const char *url, int main_frame, int user_gesture, void *userdata);
typedef void (*nk_webview_event)(int type, uint64_t token, const char *text, const char *detail,
    double progress, int flags, int error, void *userdata);
enum { NK_WEBVIEW_ANDROID=1, NK_WEBVIEW_WINDOWS=2, NK_WEBVIEW_X11=3, NK_WEBVIEW_WAYLAND=4, NK_WEBVIEW_GTK=5 };
enum { NK_WEBVIEW_STATE=1, NK_WEBVIEW_SCRIPT=2, NK_WEBVIEW_NAVIGATION_STARTED=3, NK_WEBVIEW_FOCUS=4 };
enum { NK_WEBVIEW_LOADING=1, NK_WEBVIEW_BACK=2, NK_WEBVIEW_FORWARD=4 };
enum { NK_WEBVIEW_EVALUATE=1, NK_WEBVIEW_HISTORY=2, NK_WEBVIEW_PRIVATE=4, NK_WEBVIEW_INTERCEPT=8, NK_WEBVIEW_MAIN_FRAME=16 };
NATIVEKIT_WEBVIEW_EXPORT uint32_t nk_webview_abi_version(void);
NATIVEKIT_WEBVIEW_EXPORT nk_webview *nk_webview_create(int kind, uintptr_t parent, uintptr_t display, int javascript,
    int private_browsing, const char *user_agent, nk_webview_navigation navigation,
    nk_webview_event event, void *userdata);
NATIVEKIT_WEBVIEW_EXPORT const char *nk_webview_last_error(void);
NATIVEKIT_WEBVIEW_EXPORT int nk_webview_capabilities(nk_webview *view);
NATIVEKIT_WEBVIEW_EXPORT void nk_webview_load_url(nk_webview *view, const char *url);
NATIVEKIT_WEBVIEW_EXPORT void nk_webview_load_html(nk_webview *view, const char *html, const char *base_url);
NATIVEKIT_WEBVIEW_EXPORT void nk_webview_stop(nk_webview *view);
NATIVEKIT_WEBVIEW_EXPORT void nk_webview_reload(nk_webview *view);
NATIVEKIT_WEBVIEW_EXPORT int nk_webview_back(nk_webview *view);
NATIVEKIT_WEBVIEW_EXPORT int nk_webview_forward(nk_webview *view);
NATIVEKIT_WEBVIEW_EXPORT void nk_webview_bounds(nk_webview *view, double x, double y, double width, double height);
NATIVEKIT_WEBVIEW_EXPORT void nk_webview_clip(nk_webview *view, double x, double y, double width, double height, int enabled);
NATIVEKIT_WEBVIEW_EXPORT void nk_webview_clear_focus(nk_webview *view);
NATIVEKIT_WEBVIEW_EXPORT void nk_webview_visible(nk_webview *view, int visible);
NATIVEKIT_WEBVIEW_EXPORT void nk_webview_focus(nk_webview *view);
NATIVEKIT_WEBVIEW_EXPORT void nk_webview_evaluate(nk_webview *view, uint64_t token, const char *script);
NATIVEKIT_WEBVIEW_EXPORT void nk_webview_cancel_script(nk_webview *view, uint64_t token);
NATIVEKIT_WEBVIEW_EXPORT void nk_webview_pump(nk_webview *view);
/* close revokes callbacks/userdata synchronously. Keep pumping until finished before destroy/unload. */
NATIVEKIT_WEBVIEW_EXPORT void nk_webview_close(nk_webview *view);
NATIVEKIT_WEBVIEW_EXPORT int nk_webview_finished(nk_webview *view);
NATIVEKIT_WEBVIEW_EXPORT void nk_webview_destroy(nk_webview *view);
#ifdef __cplusplus
}
#endif
#endif
