@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.desktop

import com.mcal.platform.sdl.*
import kotlinx.cinterop.*
import platform.posix.memset
import platform.windows.*

private fun notifyData(sdl: Sdl, window: COpaquePointer, value: NOTIFYICONDATAW) = memScoped {
    memset(value.ptr, 0, sizeOf<NOTIFYICONDATAW>().convert())
    val info = alloc<nk_sdl_wm_windows>(); sdl.windowInfo(window, info.ptr, info.version.ptr)
    check(info.subsystem == 1) { "SDL2 did not provide a Win32 window" }
    value.cbSize = sizeOf<NOTIFYICONDATAW>().toUInt()
    value.hWnd = checkNotNull(info.info.win.window).reinterpret()
    value.uID = 1u
}
private fun writeText(buffer: CArrayPointer<UShortVar>, capacity: Int, text: String) {
    require('\u0000' !in text)
    var length = minOf(text.length, capacity - 1)
    if (length < text.length && length > 0 && text[length - 1].isHighSurrogate()) length--
    for (index in 0 until length) buffer[index] = text[index].code.toUShort()
    buffer[length] = 0u
}
internal actual suspend fun desktopNotify(sdl: Sdl, window: COpaquePointer, title: String, body: String, installed: Boolean) = memScoped {
    val value = alloc<NOTIFYICONDATAW>(); notifyData(sdl, window, value)
    if (!installed) {
        value.uFlags = (NIF_ICON or NIF_TIP).toUInt()
        value.hIcon = LoadIconW(null, interpretCPointer<UShortVar>(32512))
        checkNotNull(value.hIcon) { "Cannot load the Windows notification icon" }
        writeText(value.szTip, 128, "NativeKit")
        check(Shell_NotifyIconW(NIM_ADD.toUInt(), value.ptr) != 0) { "Cannot add the Windows notification icon" }
    }
    try {
        value.uFlags = NIF_INFO.toUInt(); value.dwInfoFlags = NIIF_INFO.toUInt()
        writeText(value.szInfoTitle, 64, title); writeText(value.szInfo, 256, body)
        check(Shell_NotifyIconW(NIM_MODIFY.toUInt(), value.ptr) != 0) { "Cannot show the Windows notification" }
    } catch (error: Throwable) {
        if (!installed) Shell_NotifyIconW(NIM_DELETE.toUInt(), value.ptr)
        throw error
    }
}
internal actual fun desktopCloseNotifications(sdl: Sdl, window: COpaquePointer) = memScoped {
    val value = alloc<NOTIFYICONDATAW>(); notifyData(sdl, window, value)
    Shell_NotifyIconW(NIM_DELETE.toUInt(), value.ptr)
    Unit
}
