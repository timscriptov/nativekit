/* Optional development check: cc -std=c11 -fsyntax-only with SDL2 development headers. */
#include <stddef.h>
#include <SDL.h>
#include <SDL_syswm.h>
#include "nativekit_sdl2_windows.h"
#define SIZE(a,b) _Static_assert(sizeof(a)==sizeof(b), #a " size")
#define FIELD(a,b,field) _Static_assert(offsetof(a,field)==offsetof(b,field), #a "." #field)
SIZE(nk_sdl_version,SDL_version);
SIZE(nk_sdl_rect,SDL_Rect);
SIZE(nk_sdl_keysym,SDL_Keysym);
SIZE(nk_sdl_event,SDL_Event);
SIZE(nk_sdl_wm,SDL_SysWMinfo);
FIELD(nk_sdl_keysym,SDL_Keysym,mod);
FIELD(nk_sdl_keysym,SDL_Keysym,unused);
FIELD(nk_sdl_event,SDL_Event,key.keysym.scancode);
FIELD(nk_sdl_event,SDL_Event,key.keysym.mod);
FIELD(nk_sdl_event,SDL_Event,window.event);
FIELD(nk_sdl_event,SDL_Event,window.data1);
FIELD(nk_sdl_event,SDL_Event,text.text);
FIELD(nk_sdl_event,SDL_Event,edit.start);
FIELD(nk_sdl_event,SDL_Event,editExt.text);
FIELD(nk_sdl_event,SDL_Event,editExt.start);
FIELD(nk_sdl_event,SDL_Event,motion.state);
FIELD(nk_sdl_event,SDL_Event,motion.x);
FIELD(nk_sdl_event,SDL_Event,button.button);
FIELD(nk_sdl_event,SDL_Event,button.x);
FIELD(nk_sdl_event,SDL_Event,wheel.preciseX);
FIELD(nk_sdl_event,SDL_Event,wheel.mouseX);
FIELD(nk_sdl_event,SDL_Event,caxis.value);
FIELD(nk_sdl_event,SDL_Event,cbutton.state);
FIELD(nk_sdl_event,SDL_Event,cdevice.which);
/* SDL calls this member tfinger; NativeKit's declaration uses touch. */
_Static_assert(offsetof(nk_sdl_event,touch.windowID)==offsetof(SDL_Event,tfinger.windowID), "touch.windowID");
FIELD(nk_sdl_event,SDL_Event,drop.file);
FIELD(nk_sdl_event,SDL_Event,drop.windowID);
SIZE(nk_sdl_wm_windows,SDL_SysWMinfo);
FIELD(nk_sdl_wm_windows,SDL_SysWMinfo,info.win.window);
FIELD(nk_sdl_wm_windows,SDL_SysWMinfo,info.win.hdc);
FIELD(nk_sdl_wm_windows,SDL_SysWMinfo,info.win.hinstance);
