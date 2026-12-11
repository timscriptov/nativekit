@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.desktop

import com.mcal.platform.SystemServiceUnavailableException
import com.mcal.platform.PermissionStatus
import kotlinx.cinterop.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.posix.*

/** Uses the desktop notification service directly; no shell or application adapter is required. */
internal actual fun desktopNotificationPermission(): PermissionStatus = PermissionStatus.NotDetermined
internal actual fun desktopCloseNotifications(sdl: Sdl, window: COpaquePointer) {}
internal actual suspend fun desktopNotify(sdl: Sdl, window: COpaquePointer, title: String, body: String, installed: Boolean): Unit = linuxNotify(title, body)
internal suspend fun linuxNotify(title: String, body: String): Unit = withContext(Dispatchers.IO) {
    require('\u0000' !in title && '\u0000' !in body)
    val library = dlopen("libdbus-1.so.3", RTLD_NOW or RTLD_LOCAL)
        ?: throw SystemServiceUnavailableException("D-Bus is unavailable")
    try { memScoped {
        fun symbol(name: String): COpaquePointer = dlsym(library, name)
            ?: throw SystemServiceUnavailableException("D-Bus is missing $name")
        val threads = symbol("dbus_threads_init_default").reinterpret<CFunction<() -> Int>>()
        val bus = symbol("dbus_bus_get_private").reinterpret<CFunction<(Int, COpaquePointer?) -> COpaquePointer?>>()
        val exit = symbol("dbus_connection_set_exit_on_disconnect").reinterpret<CFunction<(COpaquePointer, Int) -> Unit>>()
        val close = symbol("dbus_connection_close").reinterpret<CFunction<(COpaquePointer) -> Unit>>()
        val unrefConnection = symbol("dbus_connection_unref").reinterpret<CFunction<(COpaquePointer) -> Unit>>()
        val message = symbol("dbus_message_new_method_call").reinterpret<CFunction<(CPointer<ByteVar>, CPointer<ByteVar>, CPointer<ByteVar>, CPointer<ByteVar>) -> COpaquePointer?>>()
        val unrefMessage = symbol("dbus_message_unref").reinterpret<CFunction<(COpaquePointer) -> Unit>>()
        val initialize = symbol("dbus_message_iter_init_append").reinterpret<CFunction<(COpaquePointer, COpaquePointer) -> Unit>>()
        val append = symbol("dbus_message_iter_append_basic").reinterpret<CFunction<(COpaquePointer, Int, COpaquePointer) -> Int>>()
        val open = symbol("dbus_message_iter_open_container").reinterpret<CFunction<(COpaquePointer, Int, CPointer<ByteVar>, COpaquePointer) -> Int>>()
        val finish = symbol("dbus_message_iter_close_container").reinterpret<CFunction<(COpaquePointer, COpaquePointer) -> Int>>()
        val send = symbol("dbus_connection_send_with_reply_and_block").reinterpret<CFunction<(COpaquePointer, COpaquePointer, Int, COpaquePointer?) -> COpaquePointer?>>()
        check(threads() != 0) { "Cannot initialize D-Bus threading" }
        val connection = bus(0, null) ?: throw SystemServiceUnavailableException("Session D-Bus is unavailable")
        try {
            exit(connection, 0)
            val request = message("org.freedesktop.Notifications".cstr.ptr, "/org/freedesktop/Notifications".cstr.ptr,
                "org.freedesktop.Notifications".cstr.ptr, "Notify".cstr.ptr)
                ?: error("Cannot create notification request")
            try {
                // DBusMessageIter is an opaque public ABI struct. Oversized, pointer-aligned storage
                // covers the struct on supported 32/64-bit Linux targets without copying it.
                val iter = allocArray<ULongVar>(32).reinterpret<ByteVar>()
                val child = allocArray<ULongVar>(32).reinterpret<ByteVar>()
                initialize(request, iter)
                fun string(value: String) {
                    val pointer = alloc<CPointerVar<ByteVar>>(); pointer.value = value.cstr.ptr
                    check(append(iter, 's'.code, pointer.ptr.reinterpret()) != 0)
                }
                fun integer(value: Int, type: Int) {
                    val pointer = alloc<IntVar>(); pointer.value = value
                    check(append(iter, type, pointer.ptr.reinterpret()) != 0)
                }
                string("NativeKit"); integer(0, 'u'.code); string(""); string(title); string(body)
                check(open(iter, 'a'.code, "s".cstr.ptr, child) != 0); check(finish(iter, child) != 0)
                check(open(iter, 'a'.code, "{sv}".cstr.ptr, child) != 0); check(finish(iter, child) != 0)
                integer(-1, 'i'.code)
                val reply = send(connection, request, 3000, null)
                    ?: throw SystemServiceUnavailableException("Desktop notification service is unavailable")
                unrefMessage(reply)
            } finally { unrefMessage(request) }
        } finally { close(connection); unrefConnection(connection) }
    } } finally { dlclose(library) }
}
