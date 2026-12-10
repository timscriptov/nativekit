@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.desktop

import com.mcal.platform.sdl.*
import com.mcal.rhi.*
import kotlinx.cinterop.*
import platform.windows.*
import com.mcal.platform.SystemServiceUnavailableException
import com.mcal.platform.PermissionStatus

internal actual fun desktopThreadId(): ULong = GetCurrentThreadId().toULong()
internal actual fun desktopSleep(milliseconds: UInt) { Sleep(milliseconds) }
internal actual fun desktopMonotonicMillis(): Long = GetTickCount64().toLong()
internal actual suspend fun desktopNotify(title: String, body: String): Unit =
    throw SystemServiceUnavailableException("Windows notifications are unavailable")
internal actual fun desktopNotificationPermission(): PermissionStatus = PermissionStatus.Unavailable
internal actual fun desktopPickerParent(sdl: Sdl, window: COpaquePointer): String = memScoped {
    val info = alloc<nk_sdl_wm_windows>(); sdl.windowInfo(window, info.ptr, info.version.ptr)
    check(info.subsystem == 1) { "SDL2 did not provide a Win32 window" }
    checkNotNull(info.info.win.window).rawValue.toLong().toString()
}
internal actual fun desktopRuntimePath(directory: String): String = windowsAbsolutePath("$directory/nativekit_runtime.dll")
internal actual fun desktopRecoveryBackend(current: WgpuBackend): WgpuBackend = when (current) {
    WgpuBackend.DirectX12 -> WgpuBackend.Vulkan
    WgpuBackend.Vulkan -> WgpuBackend.OpenGL
    else -> current
}
internal actual fun desktopPrepareSdl(sdl: Sdl) {
    // SDL maps pointer/window points to drawable pixels and handles monitor DPI changes.
    sdl.hint("SDL_WINDOWS_DPI_SCALING", "1")
}

private fun windowsAbsolutePath(path: String): String {
    val value = path.replace('/', '\\')
    return when {
        value.startsWith("\\\\?\\") -> value
        value.startsWith("\\\\") -> "\\\\?\\UNC\\" + value.substring(2)
        value.length >= 3 && value[1] == ':' && value[2] == '\\' -> "\\\\?\\$value"
        else -> value
    }
}

internal actual fun desktopSdlLibrary(): DesktopLibrary = memScoped {
    val path = windowsAbsolutePath("${desktopExecutableDirectory()}/SDL2.dll")
    val handle = checkNotNull(LoadLibraryExW(path.wcstr.ptr, null,
        LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR.toUInt() or LOAD_LIBRARY_SEARCH_DEFAULT_DIRS.toUInt())) {
        "NativeKit SDL2 runtime is missing or cannot load ($path, error ${GetLastError()})"
    }
    object : DesktopLibrary {
        override fun symbol(name: String): COpaquePointer? = memScoped {
            GetProcAddress(handle, name.cstr.ptr)?.reinterpret<ByteVar>()
        }
        override fun close() { check(FreeLibrary(handle) != 0) { "Cannot unload SDL2 runtime (${GetLastError()})" } }
    }
}

internal actual fun desktopSurface(sdl: Sdl, window: COpaquePointer): WgpuSurface = memScoped {
    val info = alloc<nk_sdl_wm_windows>(); sdl.windowInfo(window, info.ptr, info.version.ptr)
    check(info.subsystem == 1) { "SDL2 display backend ${info.subsystem} has no Win32 surface" }
    WgpuSurface(WgpuSurface.Kind.Win32,
        checkNotNull(info.info.win.hinstance).rawValue.toLong().toULong(),
        checkNotNull(info.info.win.window).rawValue.toLong().toULong())
}

internal actual fun desktopExecutableDirectory(): String = memScoped {
    var length = 512
    while (length <= 32768) {
        val buffer = allocArray<UShortVar>(length)
        val count = GetModuleFileNameW(null, buffer, length.toUInt())
        check(count != 0u) { "Cannot locate NativeKit application (${GetLastError()})" }
        if (count < length.toUInt()) return@memScoped buffer.toKStringFromUtf16().replace('\\', '/').substringBeforeLast('/')
        length *= 2
    }
    error("NativeKit executable path exceeds the Windows path limit")
}

internal actual fun desktopReadResource(path: String): ByteArray = memScoped {
    val name = windowsAbsolutePath(path)
    val handle = CreateFileW(name.wcstr.ptr, GENERIC_READ, FILE_SHARE_READ.toUInt(), null,
        OPEN_EXISTING.toUInt(), FILE_ATTRIBUTE_NORMAL.toUInt(), null)
    check(handle != null && handle != INVALID_HANDLE_VALUE) { "NativeKit resource is missing: $path (${GetLastError()})" }
    try {
        val size = alloc<LARGE_INTEGER>()
        check(GetFileSizeEx(handle, size.ptr) != 0) { "Cannot size NativeKit resource: $path (${GetLastError()})" }
        val count = size.QuadPart
        require(count in 1..32L * 1024 * 1024) { "NativeKit resource exceeds its byte budget: $path" }
        val bytes = ByteArray(count.toInt()); val read = alloc<DWORDVar>()
        bytes.usePinned { pinned ->
            var offset = 0
            while (offset < bytes.size) {
                check(ReadFile(handle, pinned.addressOf(offset), (bytes.size - offset).toUInt(), read.ptr, null) != 0 && read.value != 0u) {
                    "Cannot read NativeKit resource: $path (${GetLastError()})"
                }
                check(read.value in 1u..(bytes.size - offset).toUInt())
                offset += read.value.toInt()
            }
        }
        bytes
    } finally { CloseHandle(handle) }
}
