@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.desktop

import com.mcal.platform.PermissionStatus
import com.mcal.platform.SystemServiceUnavailableException
import kotlinx.cinterop.*
import platform.posix.*

internal actual fun desktopNotificationPermission(): PermissionStatus = PermissionStatus.NotDetermined
internal actual fun desktopCloseNotifications(sdl: Sdl, window: COpaquePointer) {}

/** NSUserNotificationCenter is used where the OS supplies it; no application adapter is installed. */
internal actual suspend fun desktopNotify(sdl: Sdl, window: COpaquePointer, title: String, body: String, installed: Boolean): Unit = memScoped {
    require('\u0000' !in title && '\u0000' !in body)
    val library = dlopen("/usr/lib/libobjc.A.dylib", RTLD_NOW or RTLD_LOCAL)
        ?: throw SystemServiceUnavailableException("Objective-C runtime is unavailable")
    try {
        val cls = checkNotNull(dlsym(library, "objc_getClass")).reinterpret<CFunction<(CPointer<ByteVar>) -> COpaquePointer?>>()
        val selector = checkNotNull(dlsym(library, "sel_registerName")).reinterpret<CFunction<(CPointer<ByteVar>) -> COpaquePointer?>>()
        val send0 = checkNotNull(dlsym(library, "objc_msgSend")).reinterpret<CFunction<(COpaquePointer, COpaquePointer) -> COpaquePointer?>>()
        val send1 = checkNotNull(dlsym(library, "objc_msgSend")).reinterpret<CFunction<(COpaquePointer, COpaquePointer, COpaquePointer?) -> COpaquePointer?>>()
        fun sel(name: String): COpaquePointer = checkNotNull(selector(name.cstr.ptr))
        fun type(name: String): COpaquePointer = cls(name.cstr.ptr)
            ?: throw SystemServiceUnavailableException("macOS notification class $name is unavailable")
        fun text(value: String): COpaquePointer {
            val method = checkNotNull(dlsym(library, "objc_msgSend"))
                .reinterpret<CFunction<(COpaquePointer, COpaquePointer, CPointer<ByteVar>) -> COpaquePointer?>>()
            return checkNotNull(method(type("NSString"), sel("stringWithUTF8String:"), value.cstr.ptr))
        }
        val notification = checkNotNull(send0(type("NSUserNotification"), sel("new")))
        try {
            send1(notification, sel("setTitle:"), text(title))
            send1(notification, sel("setInformativeText:"), text(body))
            val center = checkNotNull(send0(type("NSUserNotificationCenter"), sel("defaultUserNotificationCenter")))
            send1(center, sel("deliverNotification:"), notification)
        } finally { send0(notification, sel("release")) }
    } finally { dlclose(library) }
}
