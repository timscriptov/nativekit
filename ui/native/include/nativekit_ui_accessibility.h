#ifndef NATIVEKIT_UI_ACCESSIBILITY_H
#define NATIVEKIT_UI_ACCESSIBILITY_H
#include <stddef.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
/* Owner UI thread only. native_view is HWND (before first show), NSView*, UIView*,
 * or zero on Linux. IDs never reuse; window/generation must identify one host lifetime.
 * Snapshots are the common UiSemantics JSON array, <=2 MiB /4096 nodes.
 * scale maps logical node coordinates to native accessibility coordinates (1 on Apple).
 * x/y are native screen coordinates of the client origin; width/height are logical.
 * focused is a flag word: bit0 focused, bit1 screen origin unknown. Unknown-origin mode
 * omits OS geometry queries rather than inventing screen coordinates (e.g. Wayland).
 * poll queries with null/zero without consuming, and consumes only on success.
 * Foreign OS threads only enqueue bounded requests; no Kotlin userdata callbacks.
 * dispose clears requests/activation state before removing native window hooks.
 * The library's machine code must remain loaded while late OS references can exist.
 */
enum NkUiA11yStatus { NK_UI_A11Y_OK=0, NK_UI_A11Y_ERROR=-1, NK_UI_A11Y_INVALID_HANDLE=-2,
 NK_UI_A11Y_WRONG_THREAD=-3, NK_UI_A11Y_BUFFER_SMALL=-5, NK_UI_A11Y_INVALID_ARGUMENT=-6,
 NK_UI_A11Y_UNSUPPORTED=-7 };
uint32_t nk_ui_a11y_abi_version(void);
const char *nk_ui_a11y_last_error(void);
int32_t nk_ui_a11y_create(uint64_t window_id,uint64_t generation,uintptr_t native_view,const uint8_t *title,size_t title_length,uint64_t *out);
int32_t nk_ui_a11y_update(uint64_t handle,const uint8_t *snapshot,size_t length,float x,float y,float width,float height,float scale,uint32_t focused);
int32_t nk_ui_a11y_poll(uint64_t handle,uint8_t *out,size_t capacity,size_t *written);
int32_t nk_ui_a11y_dispose(uint64_t handle);
#ifdef __cplusplus
}
#endif
#endif
