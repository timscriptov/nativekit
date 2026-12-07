@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.linux

import com.mcal.platform.sdl.*
import com.mcal.rhi.WgpuSurface
import kotlinx.cinterop.*
import platform.posix.*

/** SDL2's stable C ABI. Consumers need its runtime, never development headers or an adapter. */
internal class Sdl : AutoCloseable {
    private val library = dlopen("libSDL2-2.0.so.0", RTLD_NOW or RTLD_LOCAL)
        ?: error("NativeKit requires the SDL2 runtime (2.26 or newer): ${dlerror()?.toKString()}")
    private var closed = false
    private var initialized = false
    private var x11: COpaquePointer? = null
    private fun symbol(name: String): COpaquePointer = dlsym(library, name) ?: run {
        // A constructor failure happens before init's cleanup block can run.
        closed = true; dlclose(library)
        error("SDL2 runtime is missing $name; install SDL2 2.26 or newer")
    }
    val error = symbol("SDL_GetError").reinterpret<CFunction<() -> CPointer<ByteVar>?>>()
    val init = symbol("SDL_InitSubSystem").reinterpret<CFunction<(UInt) -> Int>>()
    private val quit = symbol("SDL_QuitSubSystem").reinterpret<CFunction<(UInt) -> Unit>>()
    private val version = symbol("SDL_GetVersion").reinterpret<CFunction<(CPointer<nk_sdl_version>) -> Unit>>()
    private val create = symbol("SDL_CreateWindow").reinterpret<CFunction<(CPointer<ByteVar>, Int, Int, Int, Int, UInt) -> COpaquePointer?>>()
    val destroy = symbol("SDL_DestroyWindow").reinterpret<CFunction<(COpaquePointer) -> Unit>>()
    val size = symbol("SDL_GetWindowSize").reinterpret<CFunction<(COpaquePointer, CPointer<IntVar>, CPointer<IntVar>) -> Unit>>()
    val pixels = symbol("SDL_GetWindowSizeInPixels").reinterpret<CFunction<(COpaquePointer, CPointer<IntVar>, CPointer<IntVar>) -> Unit>>()
    val resize = symbol("SDL_SetWindowSize").reinterpret<CFunction<(COpaquePointer, Int, Int) -> Unit>>()
    val focusWindow = symbol("SDL_SetWindowInputFocus").reinterpret<CFunction<(COpaquePointer) -> Int>>()
    val flags = symbol("SDL_GetWindowFlags").reinterpret<CFunction<(COpaquePointer) -> UInt>>()
    val windowId = symbol("SDL_GetWindowID").reinterpret<CFunction<(COpaquePointer) -> UInt>>()
    private val wm = symbol("SDL_GetWindowWMInfo").reinterpret<CFunction<(COpaquePointer, CPointer<nk_sdl_wm>) -> Int>>()
    val wait = symbol("SDL_WaitEventTimeout").reinterpret<CFunction<(CPointer<nk_sdl_event>, Int) -> Int>>()
    val poll = symbol("SDL_PollEvent").reinterpret<CFunction<(CPointer<nk_sdl_event>) -> Int>>()
    val push = symbol("SDL_PushEvent").reinterpret<CFunction<(CPointer<nk_sdl_event>) -> Int>>()
    private val register = symbol("SDL_RegisterEvents").reinterpret<CFunction<(Int) -> UInt>>()
    val startText = symbol("SDL_StartTextInput").reinterpret<CFunction<() -> Unit>>()
    val stopText = symbol("SDL_StopTextInput").reinterpret<CFunction<() -> Unit>>()
    val textRect = symbol("SDL_SetTextInputRect").reinterpret<CFunction<(CPointer<nk_sdl_rect>) -> Unit>>()
    val clipboard = symbol("SDL_GetClipboardText").reinterpret<CFunction<() -> CPointer<ByteVar>?>>()
    val setClipboard = symbol("SDL_SetClipboardText").reinterpret<CFunction<(CPointer<ByteVar>) -> Int>>()
    val free = symbol("SDL_free").reinterpret<CFunction<(COpaquePointer?) -> Unit>>()
    val modifiers = symbol("SDL_GetModState").reinterpret<CFunction<() -> Int>>()
    val mouse = symbol("SDL_GetMouseState").reinterpret<CFunction<(CPointer<IntVar>, CPointer<IntVar>) -> UInt>>()
    val captureMouse = symbol("SDL_CaptureMouse").reinterpret<CFunction<(Int) -> Int>>()
    val joystickCount = symbol("SDL_NumJoysticks").reinterpret<CFunction<() -> Int>>()
    val joystickId = symbol("SDL_JoystickGetDeviceInstanceID").reinterpret<CFunction<(Int) -> Int>>()
    val isController = symbol("SDL_IsGameController").reinterpret<CFunction<(Int) -> Int>>()
    val openController = symbol("SDL_GameControllerOpen").reinterpret<CFunction<(Int) -> COpaquePointer?>>()
    val closeController = symbol("SDL_GameControllerClose").reinterpret<CFunction<(COpaquePointer) -> Unit>>()
    val controllerName = symbol("SDL_GameControllerName").reinterpret<CFunction<(COpaquePointer) -> CPointer<ByteVar>?>>()
    val openJoystick = symbol("SDL_JoystickOpen").reinterpret<CFunction<(Int) -> COpaquePointer?>>()
    val closeJoystick = symbol("SDL_JoystickClose").reinterpret<CFunction<(COpaquePointer) -> Unit>>()
    val joystickName = symbol("SDL_JoystickName").reinterpret<CFunction<(COpaquePointer) -> CPointer<ByteVar>?>>()
    val wakeEvent: UInt

    init {
        try {
            memScoped {
                val value = alloc<nk_sdl_version>(); version(value.ptr)
                check(value.major.toInt() == 2 && value.minor.toInt() >= 26) { "NativeKit requires SDL2 2.26 or newer" }
            }
            check(init(SUBSYSTEMS) == 0) { message() }; initialized = true
            wakeEvent = register(1)
            check(wakeEvent != UInt.MAX_VALUE) { message() }
            stopText()
        } catch (failure: Throwable) { close(); throw failure }
    }
    fun message(): String = error()?.toKString().orEmpty()
    fun createWindow(title: String, width: Int, height: Int): COpaquePointer = memScoped {
        checkNotNull(create(title.cstr.ptr, 0x2fff0000, 0x2fff0000, width, height, 0x2024u)) { message() }
    }
    fun surface(window: COpaquePointer): WgpuSurface = memScoped {
        val info = alloc<nk_sdl_wm>(); version(info.version.ptr)
        check(wm(window, info.ptr) != 0) { message() }
        when (info.subsystem) {
            2 -> {
                val display = checkNotNull(info.info.x11.display)
                val lib = x11 ?: checkNotNull(dlopen("libX11.so.6", RTLD_NOW or RTLD_LOCAL)) { "X11 runtime is unavailable" }.also { x11 = it }
                val screen = checkNotNull(dlsym(lib, "XDefaultScreen")).reinterpret<CFunction<(COpaquePointer) -> Int>>()
                WgpuSurface(WgpuSurface.Kind.Xlib, display.rawValue.toLong().toULong(), info.info.x11.window.toULong(), screen(display))
            }
            6 -> WgpuSurface(WgpuSurface.Kind.Wayland,
                checkNotNull(info.info.wl.display).rawValue.toLong().toULong(),
                checkNotNull(info.info.wl.surface).rawValue.toLong().toULong())
            else -> error("SDL2 display backend ${info.subsystem} has no NativeKit surface")
        }
    }
    fun wake() { memScoped { val event = alloc<nk_sdl_event>(); event.type = wakeEvent; push(event.ptr) } }
    override fun close() {
        if (closed) return
        closed = true
        x11?.let { dlclose(it) }; x11 = null
        if (initialized) {
            // These payloads are transferred to the event consumer, including on shutdown.
            memScoped {
                val event = alloc<nk_sdl_event>()
                while (poll(event.ptr) != 0) when (event.type) {
                    0x305u -> free(event.editExt.text)
                    0x1000u, 0x1001u -> free(event.drop.file)
                }
            }
            quit(SUBSYSTEMS)
        }
        dlclose(library)
    }
    companion object { private const val SUBSYSTEMS = 0x2220u }
}
