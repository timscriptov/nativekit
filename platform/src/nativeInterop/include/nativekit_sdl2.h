/* NativeKit's reduced, prefixed SDL2 ABI declarations, adapted from SDL 2.32.10.
 * This is not an upstream SDL header. No SDL implementation is included.
 *
 * Simple DirectMedia Layer
 * Copyright (C) 1997-2025 Sam Lantinga <slouken@libsdl.org>
 *
 * This software is provided 'as-is', without any express or implied
 * warranty. In no event will the authors be held liable for any damages
 * arising from the use of this software.
 * Permission is granted to anyone to use this software for any purpose,
 * including commercial applications, and to alter it and redistribute it
 * freely, subject to the following restrictions:
 * 1. The origin of this software must not be misrepresented; you must not
 *    claim that you wrote the original software. If you use this software
 *    in a product, an acknowledgment in the product documentation would be
 *    appreciated but is not required.
 * 2. Altered source versions must be plainly marked as such, and must not be
 *    misrepresented as being the original software.
 * 3. This notice may not be removed or altered from any source distribution.
 */
#ifndef NATIVEKIT_SDL2_H
#define NATIVEKIT_SDL2_H
#include <stdint.h>

typedef struct { uint8_t major, minor, patch; } nk_sdl_version;
typedef struct { int x,y,w,h; } nk_sdl_rect;
typedef struct { int scancode, sym; uint16_t mod; uint32_t unused; } nk_sdl_keysym;
typedef union nk_sdl_event {
    uint32_t type;
    struct { uint32_t type,timestamp,windowID; uint8_t event,pad1,pad2,pad3; int32_t data1,data2; } window;
    struct { uint32_t type,timestamp,windowID; uint8_t state,repeat,pad2,pad3; nk_sdl_keysym keysym; } key;
    struct { uint32_t type,timestamp,windowID; char text[32]; } text;
    struct { uint32_t type,timestamp,windowID; char text[32]; int32_t start,length; } edit;
    struct { uint32_t type,timestamp,windowID; char *text; int32_t start,length; } editExt;
    struct { uint32_t type,timestamp,windowID,which,state; int32_t x,y,xrel,yrel; } motion;
    struct { uint32_t type,timestamp,windowID,which; uint8_t button,state,clicks,pad1; int32_t x,y; } button;
    struct { uint32_t type,timestamp,windowID,which; int32_t x,y; uint32_t direction; float preciseX,preciseY; int32_t mouseX,mouseY; } wheel;
    struct { uint32_t type,timestamp; int32_t which; uint8_t button,state,pad1,pad2; } cbutton;
    struct { uint32_t type,timestamp; int32_t which; uint8_t axis,pad1,pad2,pad3; int16_t value; uint16_t pad4; } caxis;
    struct { uint32_t type,timestamp; int32_t which; } cdevice;
    struct { uint32_t type,timestamp; int64_t touchId,fingerId; float x,y,dx,dy,pressure; uint32_t windowID; } touch;
    struct { uint32_t type,timestamp; char *file; uint32_t windowID; } drop;
    uint8_t padding[56];
    uint64_t alignment;
} nk_sdl_event;
typedef struct nk_sdl_wm {
    nk_sdl_version version;
    int subsystem;
    union {
        struct { void *display; unsigned long window; } x11;
        struct { void *display,*surface,*shell_surface,*egl_window,*xdg_surface,*xdg_toplevel,*xdg_popup,*xdg_positioner; } wl;
        uint8_t dummy[64];
    } info;
} nk_sdl_wm;
#endif
