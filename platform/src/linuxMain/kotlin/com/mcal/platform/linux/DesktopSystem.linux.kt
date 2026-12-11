@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.desktop

import com.mcal.platform.sdl.*
import com.mcal.rhi.*
import kotlinx.cinterop.*
import platform.posix.*

internal actual fun desktopThreadId(): ULong = pthread_self()
internal actual fun desktopSleep(milliseconds: UInt) { usleep(milliseconds * 1000u) }
internal actual fun desktopRuntimePath(directory: String): String = "$directory/lib/libnativekit_runtime.so"
internal actual fun desktopRecoveryBackend(current: WgpuBackend): WgpuBackend =
    if (current == WgpuBackend.Vulkan) WgpuBackend.OpenGL else current
internal actual fun desktopPrepareSdl(sdl: Sdl) {}
internal actual fun desktopReleasePickerPaths(paths: List<String>) {}
internal actual fun desktopPickerParent(sdl: Sdl, window: COpaquePointer): String = memScoped {
    val info = alloc<nk_sdl_wm>(); sdl.windowInfo(window, info.ptr, info.version.ptr)
    if (info.subsystem == 2) "x11:${info.info.x11.window.toULong().toString(16)}" else ""
}
internal actual fun desktopSdlLibrary(): DesktopLibrary {
    val handle = checkNotNull(dlopen("libSDL2-2.0.so.0", RTLD_NOW or RTLD_LOCAL)) {
        "NativeKit requires the SDL2 runtime (2.26 or newer): ${dlerror()?.toKString()}"
    }
    return object : DesktopLibrary {
        override fun symbol(name: String): COpaquePointer? = dlsym(handle, name)
        override fun close() { check(dlclose(handle) == 0) { "Cannot unload SDL2 runtime" } }
    }
}
internal actual fun desktopSurface(sdl: Sdl, window: COpaquePointer): WgpuSurface = memScoped {
    val info = alloc<nk_sdl_wm>(); sdl.windowInfo(window, info.ptr, info.version.ptr)
    when (info.subsystem) {
        2 -> {
            val display = checkNotNull(info.info.x11.display)
            val lib = checkNotNull(dlopen("libX11.so.6", RTLD_NOW or RTLD_LOCAL)) { "X11 runtime is unavailable" }
            try {
                val screen = checkNotNull(dlsym(lib, "XDefaultScreen")).reinterpret<CFunction<(COpaquePointer) -> Int>>()
                WgpuSurface(WgpuSurface.Kind.Xlib, display.rawValue.toLong().toULong(), info.info.x11.window.toULong(), screen(display))
            } finally { dlclose(lib) }
        }
        6 -> WgpuSurface(WgpuSurface.Kind.Wayland,
            checkNotNull(info.info.wl.display).rawValue.toLong().toULong(),
            checkNotNull(info.info.wl.surface).rawValue.toLong().toULong())
        else -> error("SDL2 display backend ${info.subsystem} has no NativeKit surface")
    }
}

internal actual fun desktopMonotonicMillis(): Long = memScoped {
    val time = alloc<timespec>(); check(clock_gettime(CLOCK_MONOTONIC, time.ptr) == 0)
    time.tv_sec * 1000L + time.tv_nsec / 1_000_000L
}
internal actual fun desktopExecutableDirectory(): String = memScoped {
    val bytes = allocArray<ByteVar>(4096)
    val count = readlink("/proc/self/exe", bytes, 4096u).toInt()
    check(count in 1..4095) { "Cannot locate NativeKit application resources" }
    bytes.readBytes(count).decodeToString().substringBeforeLast('/')
}
internal actual fun desktopReadResource(path: String): ByteArray {
    val file = checkNotNull(fopen(path, "rb")) { "NativeKit resource is missing: $path" }
    try {
        check(fseek(file, 0, SEEK_END) == 0)
        val count = ftell(file); require(count in 1..32L * 1024 * 1024)
        check(fseek(file, 0, SEEK_SET) == 0)
        return ByteArray(count.toInt()).also { bytes -> bytes.usePinned {
            check(fread(it.addressOf(0), 1u, bytes.size.toULong(), file) == bytes.size.toULong()) { "Cannot read NativeKit resource: $path" }
        } }
    } finally { fclose(file) }
}
