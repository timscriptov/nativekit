#ifndef NATIVEKIT_ANDROID_HOST_H
#define NATIVEKIT_ANDROID_HOST_H
#include <android/native_activity.h>
#include <android/native_window.h>
#include <android/input.h>
#include <android/looper.h>
#include <android/asset_manager.h>
#include <android/configuration.h>
#include <android/log.h>
#include <dlfcn.h>
#include <stdlib.h>

typedef void (*NKAndroidEvent)(void *, int, void *, int);
typedef int (*NKAndroidInput)(void *, void *);
typedef void (*NKAndroidFrame)(void *, long);
typedef struct NKAndroidHost {
    ANativeActivity *activity;
    AInputQueue *queue;
    void *owner;
    NKAndroidEvent event;
    NKAndroidInput input;
    NKAndroidFrame frame;
    int pending, destroyed;
    ARect content;
} NKAndroidHost;

static void nk_android_emit(ANativeActivity *a, int kind, void *value, int code) {
    NKAndroidHost *h = a->instance;
    if (h && !h->destroyed) h->event(h->owner, kind, value, code);
}
static void nk_android_start(ANativeActivity *a) { nk_android_emit(a, 1, NULL, 0); }
static void nk_android_resume(ANativeActivity *a) { nk_android_emit(a, 2, NULL, 0); }
static void nk_android_pause(ANativeActivity *a) { nk_android_emit(a, 3, NULL, 0); }
static void nk_android_stop(ANativeActivity *a) { nk_android_emit(a, 4, NULL, 0); }
static void nk_android_release(NKAndroidHost *h) { h->event(h->owner, 0, NULL, 0); free(h); }
static void nk_android_destroy(ANativeActivity *a) {
    NKAndroidHost *h = a->instance; if (!h) return;
    h->destroyed = 1;
    if (h->queue) { AInputQueue_detachLooper(h->queue); h->queue = NULL; }
    h->event(h->owner, 5, NULL, 0);
    a->instance = NULL; h->activity = NULL;
    if (!h->pending) nk_android_release(h);
}
static void nk_android_focus(ANativeActivity *a, int value) { nk_android_emit(a, 6, NULL, value); }
static void nk_android_window(ANativeActivity *a, ANativeWindow *w) { nk_android_emit(a, 7, w, 0); }
static void nk_android_resize(ANativeActivity *a, ANativeWindow *w) { nk_android_emit(a, 8, w, 0); }
static void nk_android_redraw(ANativeActivity *a, ANativeWindow *w) { nk_android_emit(a, 12, w, 0); }
static void nk_android_low_memory(ANativeActivity *a) { nk_android_emit(a, 13, NULL, 0); }
static void nk_android_window_gone(ANativeActivity *a, ANativeWindow *w) { nk_android_emit(a, 9, w, 0); }
static void nk_android_config(ANativeActivity *a) { nk_android_emit(a, 10, NULL, 0); }
static void nk_android_rect(ANativeActivity *a, const ARect *r) {
    NKAndroidHost *h = a->instance; if (h) h->content = *r;
    nk_android_emit(a, 10, NULL, 0);
}
static int nk_android_input_ready(int fd, int events, void *value) {
    (void)fd; (void)events;
    NKAndroidHost *h = value; AInputEvent *event = NULL;
    while (h->queue && AInputQueue_getEvent(h->queue, &event) >= 0) {
        if (AInputQueue_preDispatchEvent(h->queue, event)) continue;
        int handled = h->input(h->owner, event);
        AInputQueue_finishEvent(h->queue, event, handled != 0);
    }
    return 1;
}
static void nk_android_queue(ANativeActivity *a, AInputQueue *q) {
    NKAndroidHost *h = a->instance; h->queue = q;
    AInputQueue_attachLooper(q, ALooper_forThread(), ALOOPER_POLL_CALLBACK, nk_android_input_ready, h);
}
static void nk_android_queue_gone(ANativeActivity *a, AInputQueue *q) {
    NKAndroidHost *h = a->instance; AInputQueue_detachLooper(q);
    if (h) { h->queue = NULL; h->event(h->owner, 11, NULL, 0); }
}
static void nk_android_frame_callback(long nanos, void *value) {
    NKAndroidHost *h = value; h->pending = 0;
    if (h->destroyed) nk_android_release(h); else h->frame(h->owner, nanos);
}
/* Late-bind API 24 symbols: published KLIBs do not depend on a particular NDK sysroot. */
typedef void *(*NKGetChoreographer)(void);
typedef void (*NKPostFrame)(void *, void (*)(long, void *), void *);
static NKGetChoreographer nk_get_choreographer;
static NKPostFrame nk_post_frame;
static int nk_android_schedule(NKAndroidHost *h) {
    if (!h || h->destroyed) return 0;
    if (h->pending) return 1;
    h->pending = 1;
    nk_post_frame(nk_get_choreographer(), nk_android_frame_callback, h);
    return 1;
}
static NKAndroidHost *nk_android_install(void *value, void *owner, NKAndroidEvent event,
                                       NKAndroidInput input, NKAndroidFrame frame) {
    ANativeActivity *a = value;
    if (!a || a->sdkVersion < 26 || a->instance || !ALooper_forThread()) return NULL;
    void *android = dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
    if (!android) return NULL;
    nk_get_choreographer = (NKGetChoreographer)dlsym(android, "AChoreographer_getInstance");
    nk_post_frame = (NKPostFrame)dlsym(android, "AChoreographer_postFrameCallback");
    if (!nk_get_choreographer || !nk_post_frame) { dlclose(android); return NULL; }
    /* NativeActivity can unload its SO before an already posted frame or coroutine finishes. */
    static void *code_owner;
    if (!code_owner) {
        Dl_info info;
        if (!dladdr((void *)nk_android_frame_callback, &info) || !info.dli_fname ||
            !(code_owner = dlopen(info.dli_fname, RTLD_NOW | RTLD_LOCAL))) { dlclose(android); return NULL; }
    }
    NKAndroidHost *h = calloc(1, sizeof(*h));
    if (!h) { dlclose(android); return NULL; }
    h->activity = a; h->owner = owner; h->event = event; h->input = input; h->frame = frame;
    a->instance = h;
    ANativeActivityCallbacks *cb = a->callbacks;
    cb->onStart = nk_android_start; cb->onResume = nk_android_resume;
    cb->onPause = nk_android_pause; cb->onStop = nk_android_stop; cb->onDestroy = nk_android_destroy;
    cb->onWindowFocusChanged = nk_android_focus;
    cb->onNativeWindowCreated = nk_android_window; cb->onNativeWindowResized = nk_android_resize;
    cb->onNativeWindowRedrawNeeded = nk_android_redraw;
    cb->onNativeWindowDestroyed = nk_android_window_gone;
    cb->onInputQueueCreated = nk_android_queue; cb->onInputQueueDestroyed = nk_android_queue_gone;
    cb->onConfigurationChanged = nk_android_config; cb->onContentRectChanged = nk_android_rect;
    cb->onLowMemory = nk_android_low_memory;
    dlclose(android);
    return h;
}
static float nk_android_density(NKAndroidHost *h) {
    AConfiguration *config = AConfiguration_new();
    if (!config) return 1.f;
    AConfiguration_fromAssetManager(config, h->activity->assetManager);
    int density = AConfiguration_getDensity(config); AConfiguration_delete(config);
    return density > 0 && density < 0xfffe ? density / 160.f : 1.f;
}
static void nk_android_insets(NKAndroidHost *h, int width, int height, int *out) {
    ARect r = h->content;
    out[0] = r.left; out[1] = r.top;
    out[2] = r.right > r.left ? width - r.right : 0;
    out[3] = r.bottom > r.top ? height - r.bottom : 0;
}
static int nk_android_asset_size(NKAndroidHost *h, const char *path) {
    AAsset *a = AAssetManager_open(h->activity->assetManager, path, AASSET_MODE_BUFFER);
    if (!a) return -1;
    off_t size = AAsset_getLength(a); AAsset_close(a);
    return size > 0 && size <= 32 * 1024 * 1024 ? (int)size : -1;
}
static int nk_android_asset_read(NKAndroidHost *h, const char *path, void *bytes, int size) {
    AAsset *a = AAssetManager_open(h->activity->assetManager, path, AASSET_MODE_BUFFER);
    if (!a) return 0;
    int offset = 0;
    while (offset < size) { int n = AAsset_read(a, (char *)bytes + offset, size - offset); if (n <= 0) break; offset += n; }
    AAsset_close(a); return offset == size;
}
static void nk_android_finish(NKAndroidHost *h) { if (h && h->activity) ANativeActivity_finish(h->activity); }
static void nk_android_log(const char *text) { __android_log_write(ANDROID_LOG_ERROR, "NativeKit", text); }
#endif
