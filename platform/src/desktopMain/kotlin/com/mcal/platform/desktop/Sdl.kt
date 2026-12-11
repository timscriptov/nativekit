@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.desktop

import com.mcal.platform.sdl.*
import com.mcal.rhi.WgpuSurface
import kotlinx.cinterop.*

/** SDL2's stable C ABI. Consumers need its runtime, never development headers or an adapter. */
internal class Sdl : AutoCloseable {
    private val library = desktopSdlLibrary()
    private var closed = false
    private var initialized = false
    private fun symbol(name: String): COpaquePointer = library.symbol(name) ?: run {
        // A constructor failure happens before init's cleanup block can run.
        closed = true; library.close()
        error("SDL2 runtime is missing $name; install SDL2 2.26 or newer")
    }
    val error = symbol("SDL_GetError").reinterpret<CFunction<() -> CPointer<ByteVar>?>>()
    val init = symbol("SDL_InitSubSystem").reinterpret<CFunction<(UInt) -> Int>>()
    private val ready = symbol("SDL_SetMainReady").reinterpret<CFunction<() -> Unit>>()
    private val quit = symbol("SDL_QuitSubSystem").reinterpret<CFunction<(UInt) -> Unit>>()
    private val version = symbol("SDL_GetVersion").reinterpret<CFunction<(CPointer<nk_sdl_version>) -> Unit>>()
    private val create = symbol("SDL_CreateWindow").reinterpret<CFunction<(CPointer<ByteVar>, Int, Int, Int, Int, UInt) -> COpaquePointer?>>()
    val destroy = symbol("SDL_DestroyWindow").reinterpret<CFunction<(COpaquePointer) -> Unit>>()
    val show = symbol("SDL_ShowWindow").reinterpret<CFunction<(COpaquePointer) -> Unit>>()
    val position = symbol("SDL_GetWindowPosition").reinterpret<CFunction<(COpaquePointer, CPointer<IntVar>, CPointer<IntVar>) -> Unit>>()
    val borders = symbol("SDL_GetWindowBordersSize").reinterpret<CFunction<(COpaquePointer, CPointer<IntVar>, CPointer<IntVar>, CPointer<IntVar>, CPointer<IntVar>) -> Int>>()
    val size = symbol("SDL_GetWindowSize").reinterpret<CFunction<(COpaquePointer, CPointer<IntVar>, CPointer<IntVar>) -> Unit>>()
    val pixels = symbol("SDL_GetWindowSizeInPixels").reinterpret<CFunction<(COpaquePointer, CPointer<IntVar>, CPointer<IntVar>) -> Unit>>()
    val resize = symbol("SDL_SetWindowSize").reinterpret<CFunction<(COpaquePointer, Int, Int) -> Unit>>()
    val focusWindow = symbol("SDL_SetWindowInputFocus").reinterpret<CFunction<(COpaquePointer) -> Int>>()
    val flags = symbol("SDL_GetWindowFlags").reinterpret<CFunction<(COpaquePointer) -> UInt>>()
    val windowId = symbol("SDL_GetWindowID").reinterpret<CFunction<(COpaquePointer) -> UInt>>()
    private val wm = symbol("SDL_GetWindowWMInfo").reinterpret<CFunction<(COpaquePointer, COpaquePointer) -> Int>>()
    private val setHint = symbol("SDL_SetHint").reinterpret<CFunction<(CPointer<ByteVar>, CPointer<ByteVar>) -> Int>>()
    val wait = symbol("SDL_WaitEventTimeout").reinterpret<CFunction<(CPointer<nk_sdl_event>, Int) -> Int>>()
    val poll = symbol("SDL_PollEvent").reinterpret<CFunction<(CPointer<nk_sdl_event>) -> Int>>()
    val push = symbol("SDL_PushEvent").reinterpret<CFunction<(CPointer<nk_sdl_event>) -> Int>>()
    private val register = symbol("SDL_RegisterEvents").reinterpret<CFunction<(Int) -> UInt>>()
    val startText = symbol("SDL_StartTextInput").reinterpret<CFunction<() -> Unit>>()
    val stopText = symbol("SDL_StopTextInput").reinterpret<CFunction<() -> Unit>>()
    val textRect = symbol("SDL_SetTextInputRect").reinterpret<CFunction<(CPointer<nk_sdl_rect>) -> Unit>>()
    val openUrl = symbol("SDL_OpenURL").reinterpret<CFunction<(CPointer<ByteVar>) -> Int>>()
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
            ready()
            desktopPrepareSdl(this)
            check(init(SUBSYSTEMS) == 0) { message() }; initialized = true
            wakeEvent = register(1)
            check(wakeEvent != UInt.MAX_VALUE) { message() }
            stopText()
        } catch (failure: Throwable) { close(); throw failure }
    }
    fun message(): String = error()?.toKString().orEmpty()
    fun createWindow(title: String, width: Int, height: Int): COpaquePointer = memScoped {
        // Accessibility adapters must attach to a hidden HWND before the first show/focus.
        checkNotNull(create(title.cstr.ptr, 0x2fff0000, 0x2fff0000, width, height, 0x2028u)) { message() }
    }
    fun surface(window: COpaquePointer): WgpuSurface = desktopSurface(this, window)
    fun windowInfo(window: COpaquePointer, info: COpaquePointer, versionInfo: CPointer<nk_sdl_version>) {
        version(versionInfo)
        check(wm(window, info) != 0) { message() }
    }
    fun hint(name: String, value: String): Boolean = memScoped { setHint(name.cstr.ptr, value.cstr.ptr) != 0 }
    fun wake() { memScoped { val event = alloc<nk_sdl_event>(); event.type = wakeEvent; push(event.ptr) } }
    override fun close() {
        if (closed) return
        closed = true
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
        library.close()
    }
    companion object { private const val SUBSYSTEMS = 0x2220u }
}
