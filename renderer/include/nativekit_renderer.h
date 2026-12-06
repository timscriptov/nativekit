#ifndef NATIVEKIT_RENDERER_H
#define NATIVEKIT_RENDERER_H
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif

/* All context operations run on the creating thread. IDs are opaque and never reused.
 * Commands/pixels are borrowed for one call; Rust copies uploads before returning.
 * Window/view objects live until detach/destroy. Display connections live until destroy.
 * After detach, resize cannot revive the old native surface: explicitly attach a new one.
 * Apple view/surface calls run on the application's main thread.
 */
enum NkStatus {
    NK_OK = 0, NK_RETRY = 1, NK_SUSPENDED = 2,
    NK_ERROR = -1, NK_INVALID_HANDLE = -2, NK_WRONG_THREAD = -3,
    NK_DEVICE_LOST = -4, NK_BUFFER_SMALL = -5, NK_INVALID_ARGUMENT = -6
};
enum NkBackend { NK_AUTO = 0, NK_VULKAN = 1, NK_METAL = 2, NK_DIRECTX12 = 3, NK_OPENGL = 4, NK_WEBGPU = 5 };
enum NkSurfaceKind { NK_OFFSCREEN = 0, NK_XLIB = 1, NK_WAYLAND = 2, NK_WIN32 = 3, NK_APPKIT = 4, NK_UIKIT = 5, NK_ANDROID = 6 };
enum NkBrush { NK_SOLID = 0, NK_STROKE = 1, NK_GLYPH = 2, NK_GLASS = 3, NK_IMAGE = 4 };
enum NkFlags { NK_SOFTWARE_ADAPTER = 1 };

typedef struct NkSurface {
    uint32_t kind, reserved;
    uintptr_t display, window;
    int32_t screen;
    uint32_t reserved2;
} NkSurface;
/* window: XID, wl_surface*, HWND, NSView*, UIView*, or ANativeWindow* respectively.
 * display: Display* or wl_display* for XLIB/WAYLAND; zero for other kinds.
 * All reserved fields must be zero. A null descriptor creates an offscreen context.
 */
typedef struct NkQuad { float rect[4], tint[4], uv_rect[4], shape[4]; } NkQuad;
/* rect: logical x/y/width/height. tint: straight RGBA floats. shape: radius/stroke/brush/rotation radians. */
typedef struct NkCommand { NkQuad quad; uint64_t image; float clip[4]; uint32_t has_clip, reserved; } NkCommand;
typedef struct NkCapabilities { uint32_t backend, hardware, max_texture_size, name_bytes; } NkCapabilities;

uint32_t nk_renderer_abi_version(void);
const char *nk_renderer_last_error(void); /* UTF-8; valid until the next API call on this thread. */
int32_t nk_renderer_create(const NkSurface *, uint32_t width, uint32_t height, float scale, uint32_t backend, uint32_t flags, uint64_t *handle);
int32_t nk_renderer_destroy(uint64_t handle);
int32_t nk_renderer_resize(uint64_t handle, uint32_t width, uint32_t height, float scale); /* zero extent suspends frames */
int32_t nk_renderer_attach(uint64_t handle, const NkSurface *surface);
int32_t nk_renderer_detach(uint64_t handle);
int32_t nk_renderer_upload(uint64_t handle, uint64_t image, uint32_t width, uint32_t height, uint32_t mask, const uint8_t *pixels, size_t length);
int32_t nk_renderer_remove_image(uint64_t handle, uint64_t image);
int32_t nk_renderer_render(uint64_t handle, uint32_t clear_argb, const NkCommand *commands, size_t count);
/* Query names/pixels with null buffer and zero capacity, allocate the reported size, then call again. */
int32_t nk_renderer_info(uint64_t handle, NkCapabilities *, uint8_t *name, size_t name_capacity);
int32_t nk_renderer_read_pixels(uint64_t handle, uint8_t *pixels, size_t capacity, size_t *written);
#ifdef __cplusplus
}
#endif
#endif
