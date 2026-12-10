@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.desktop

import com.mcal.platform.sdl.*
import com.mcal.rhi.*
import kotlinx.cinterop.*
import platform.posix.*

private const val SYSTEM_LIBRARY = "/usr/lib/libSystem.B.dylib"
private const val OBJC_LIBRARY = "/usr/lib/libobjc.A.dylib"

internal actual fun desktopThreadId(): ULong {
    val lib = checkNotNull(dlopen(SYSTEM_LIBRARY, RTLD_NOW or RTLD_LOCAL))
    try {
        val self = checkNotNull(dlsym(lib, "pthread_self")).reinterpret<CFunction<() -> COpaquePointer?>>()
        return checkNotNull(self()).rawValue.toLong().toULong()
    } finally { dlclose(lib) }
}
internal actual fun desktopSleep(milliseconds: UInt) { usleep(milliseconds * 1000u) }
internal actual fun desktopMonotonicMillis(): Long = memScoped {
    val now = alloc<timespec>(); check(clock_gettime(CLOCK_MONOTONIC, now.ptr) == 0)
    now.tv_sec * 1000L + now.tv_nsec / 1_000_000L
}
internal actual fun desktopPrepareSdl(sdl: Sdl) {
    val library = checkNotNull(dlopen(SYSTEM_LIBRARY, RTLD_NOW or RTLD_LOCAL))
    try {
        val main = checkNotNull(dlsym(library, "pthread_main_np")).reinterpret<CFunction<() -> Int>>()
        check(main() == 1) { "The macOS window must start on the process main thread" }
    } finally { dlclose(library) }
}
internal actual fun desktopRuntimePath(directory: String): String = "$directory/lib/libnativekit_runtime.dylib"
internal actual fun desktopRecoveryBackend(current: WgpuBackend): WgpuBackend = current
internal actual fun desktopSdlLibrary(): DesktopLibrary {
    val path = "${desktopExecutableDirectory()}/lib/libSDL2.dylib"
    val handle = dlopen(path, RTLD_NOW or RTLD_LOCAL) ?: error("NativeKit SDL2 runtime is missing: $path")
    return object : DesktopLibrary {
        override fun symbol(name: String): COpaquePointer? = dlsym(handle, name)
        override fun close() { check(dlclose(handle) == 0) { "Cannot unload SDL2 runtime" } }
    }
}
internal actual fun desktopSurface(sdl: Sdl, window: COpaquePointer): WgpuSurface = memScoped {
    val info = alloc<nk_sdl_wm>(); sdl.windowInfo(window, info.ptr, info.version.ptr)
    check(info.subsystem == 4) { "SDL2 did not provide a Cocoa window" }
    // SDL's Cocoa union starts with NSWindow*. The SDL window owns the view through surface detach.
    val nativeWindow = checkNotNull(info.info.x11.display)
    val objc = checkNotNull(dlopen(OBJC_LIBRARY, RTLD_NOW or RTLD_LOCAL))
    try {
        val selector = checkNotNull(dlsym(objc, "sel_registerName"))
            .reinterpret<CFunction<(CPointer<ByteVar>) -> COpaquePointer?>>()
        val send = checkNotNull(dlsym(objc, "objc_msgSend"))
            .reinterpret<CFunction<(COpaquePointer, COpaquePointer) -> COpaquePointer?>>()
        val view = checkNotNull(send(nativeWindow, checkNotNull(selector("contentView".cstr.ptr))))
        WgpuSurface(WgpuSurface.Kind.AppKit, window = view.rawValue.toLong().toULong())
    } finally { dlclose(objc) }
}
internal actual fun desktopExecutableDirectory(): String = memScoped {
    val library = checkNotNull(dlopen(SYSTEM_LIBRARY, RTLD_NOW or RTLD_LOCAL))
    try {
        val get = checkNotNull(dlsym(library, "_NSGetExecutablePath"))
            .reinterpret<CFunction<(CPointer<ByteVar>, CPointer<UIntVar>) -> Int>>()
        val size = alloc<UIntVar>(); size.value = 4096u
        val buffer = allocArray<ByteVar>(4096)
        check(get(buffer, size.ptr) == 0) { "Cannot locate NativeKit executable" }
        val canonical = realpath(buffer, null) ?: error("Cannot resolve NativeKit executable path")
        try { canonical.toKString().substringBeforeLast('/') } finally { free(canonical) }
    } finally { dlclose(library) }
}
internal actual fun desktopReadResource(path: String): ByteArray {
    val file = checkNotNull(fopen(path, "rb")) { "NativeKit resource is missing: $path" }
    try {
        check(fseek(file, 0, SEEK_END) == 0)
        val count = ftell(file); require(count in 1..32L * 1024 * 1024)
        check(fseek(file, 0, SEEK_SET) == 0)
        return ByteArray(count.toInt()).also { bytes -> bytes.usePinned {
            check(fread(it.addressOf(0), 1u, bytes.size.toULong(), file) == bytes.size.toULong())
        } }
    } finally { fclose(file) }
}

internal actual fun desktopPickerParent(sdl: Sdl, window: COpaquePointer): String = ""
