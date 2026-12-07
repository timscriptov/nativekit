/* NativeKit's Win64 SDL2 WM layout; the reduced SDL ABI and its notice are in nativekit_sdl2.h. */
#ifndef NATIVEKIT_SDL2_WINDOWS_H
#define NATIVEKIT_SDL2_WINDOWS_H
#include "nativekit_sdl2.h"
typedef struct nk_sdl_wm_windows {
    nk_sdl_version version;
    int subsystem;
    union {
        struct { void *window, *hdc, *hinstance; } win;
        uint8_t dummy[64];
    } info;
} nk_sdl_wm_windows;
#endif
