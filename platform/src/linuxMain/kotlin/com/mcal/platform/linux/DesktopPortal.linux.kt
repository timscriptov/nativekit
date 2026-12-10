@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.desktop

import com.mcal.platform.FilePickerOptions
import com.mcal.platform.SystemServiceUnavailableException
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.posix.*

/** Portal requests use a private bus connection, so cancellation can close only this dialog. */
internal actual suspend fun desktopPickPaths(parent: String, options: FilePickerOptions): List<String> = withContext(Dispatchers.IO) {
    require(options.mediaTypes.size <= 32 && options.mediaTypes.all { it.isNotBlank() && '\u0000' !in it && '/' in it })
    val job = currentCoroutineContext()[Job]
    val library = dlopen("libdbus-1.so.3", RTLD_NOW or RTLD_LOCAL)
        ?: throw SystemServiceUnavailableException("D-Bus is unavailable")
    try { memScoped {
        fun sym(name: String): COpaquePointer = dlsym(library, name)
            ?: throw SystemServiceUnavailableException("D-Bus is missing $name")
        val threads = sym("dbus_threads_init_default").reinterpret<CFunction<() -> Int>>()
        val bus = sym("dbus_bus_get_private").reinterpret<CFunction<(Int, COpaquePointer?) -> COpaquePointer?>>()
        val exit = sym("dbus_connection_set_exit_on_disconnect").reinterpret<CFunction<(COpaquePointer, Int) -> Unit>>()
        val close = sym("dbus_connection_close").reinterpret<CFunction<(COpaquePointer) -> Unit>>()
        val unrefConnection = sym("dbus_connection_unref").reinterpret<CFunction<(COpaquePointer) -> Unit>>()
        val addMatch = sym("dbus_bus_add_match").reinterpret<CFunction<(COpaquePointer, CPointer<ByteVar>, COpaquePointer?) -> Unit>>()
        val flush = sym("dbus_connection_flush").reinterpret<CFunction<(COpaquePointer) -> Unit>>()
        val call = sym("dbus_message_new_method_call").reinterpret<CFunction<(CPointer<ByteVar>, CPointer<ByteVar>, CPointer<ByteVar>, CPointer<ByteVar>) -> COpaquePointer?>>()
        val unref = sym("dbus_message_unref").reinterpret<CFunction<(COpaquePointer) -> Unit>>()
        val initAppend = sym("dbus_message_iter_init_append").reinterpret<CFunction<(COpaquePointer, COpaquePointer) -> Unit>>()
        val append = sym("dbus_message_iter_append_basic").reinterpret<CFunction<(COpaquePointer, Int, COpaquePointer) -> Int>>()
        val open = sym("dbus_message_iter_open_container").reinterpret<CFunction<(COpaquePointer, Int, CPointer<ByteVar>?, COpaquePointer) -> Int>>()
        val end = sym("dbus_message_iter_close_container").reinterpret<CFunction<(COpaquePointer, COpaquePointer) -> Int>>()
        val reply = sym("dbus_connection_send_with_reply_and_block").reinterpret<CFunction<(COpaquePointer, COpaquePointer, Int, COpaquePointer?) -> COpaquePointer?>>()
        val send = sym("dbus_connection_send").reinterpret<CFunction<(COpaquePointer, COpaquePointer, CPointer<UIntVar>?) -> Int>>()
        val read = sym("dbus_connection_read_write").reinterpret<CFunction<(COpaquePointer, Int) -> Int>>()
        val pop = sym("dbus_connection_pop_message").reinterpret<CFunction<(COpaquePointer) -> COpaquePointer?>>()
        val isSignal = sym("dbus_message_is_signal").reinterpret<CFunction<(COpaquePointer, CPointer<ByteVar>, CPointer<ByteVar>) -> Int>>()
        val getPath = sym("dbus_message_get_path").reinterpret<CFunction<(COpaquePointer) -> CPointer<ByteVar>?>>()
        val iterInit = sym("dbus_message_iter_init").reinterpret<CFunction<(COpaquePointer, COpaquePointer) -> Int>>()
        val argType = sym("dbus_message_iter_get_arg_type").reinterpret<CFunction<(COpaquePointer) -> Int>>()
        val basic = sym("dbus_message_iter_get_basic").reinterpret<CFunction<(COpaquePointer, COpaquePointer) -> Unit>>()
        val recurse = sym("dbus_message_iter_recurse").reinterpret<CFunction<(COpaquePointer, COpaquePointer) -> Unit>>()
        val next = sym("dbus_message_iter_next").reinterpret<CFunction<(COpaquePointer) -> Int>>()
        fun iter(): CPointer<ByteVar> = allocArray<ULongVar>(32).reinterpret()
        fun string(iterator: COpaquePointer, value: String) {
            val pointer = alloc<CPointerVar<ByteVar>>(); pointer.value = value.cstr.ptr
            check(append(iterator, 's'.code, pointer.ptr.reinterpret()) != 0)
        }
        fun readString(iterator: COpaquePointer): String {
            val value = alloc<CPointerVar<ByteVar>>(); basic(iterator, value.ptr.reinterpret())
            return checkNotNull(value.value).toKString()
        }
        check(threads() != 0)
        val connection = bus(0, null) ?: throw SystemServiceUnavailableException("Session D-Bus is unavailable")
        var requestPath: String? = null
        var completed = false
        try {
            exit(connection, 0)
            addMatch(connection, "type='signal',sender='org.freedesktop.portal.Desktop',interface='org.freedesktop.portal.Request',member='Response'".cstr.ptr, null)
            flush(connection)
            val message = call("org.freedesktop.portal.Desktop".cstr.ptr, "/org/freedesktop/portal/desktop".cstr.ptr,
                "org.freedesktop.portal.FileChooser".cstr.ptr, "OpenFile".cstr.ptr)
                ?: error("Cannot create portal request")
            try {
                val args = iter(); initAppend(message, args)
                string(args, parent); string(args, "Select files")
                val optionsIter = iter(); val entry = iter(); val variant = iter()
                check(open(args, 'a'.code, "{sv}".cstr.ptr, optionsIter) != 0)
                check(open(optionsIter, 'e'.code, null, entry) != 0); string(entry, "multiple")
                check(open(entry, 'v'.code, "b".cstr.ptr, variant) != 0)
                val multiple = alloc<IntVar>(); multiple.value = if (options.multiple) 1 else 0
                check(append(variant, 'b'.code, multiple.ptr.reinterpret()) != 0)
                check(end(entry, variant) != 0); check(end(optionsIter, entry) != 0)
                if (options.mediaTypes.isNotEmpty()) {
                    val filterEntry = iter(); val filterVariant = iter(); val filters = iter(); val filter = iter()
                    val patterns = iter()
                    check(open(optionsIter, 'e'.code, null, filterEntry) != 0); string(filterEntry, "filters")
                    check(open(filterEntry, 'v'.code, "a(sa(us))".cstr.ptr, filterVariant) != 0)
                    check(open(filterVariant, 'a'.code, "(sa(us))".cstr.ptr, filters) != 0)
                    check(open(filters, 'r'.code, null, filter) != 0); string(filter, "Files")
                    check(open(filter, 'a'.code, "(us)".cstr.ptr, patterns) != 0)
                    for (mime in options.mediaTypes) {
                        val pattern = iter(); check(open(patterns, 'r'.code, null, pattern) != 0)
                        val kind = alloc<UIntVar>(); kind.value = 1u
                        check(append(pattern, 'u'.code, kind.ptr.reinterpret()) != 0); string(pattern, mime)
                        check(end(patterns, pattern) != 0)
                    }
                    check(end(filter, patterns) != 0); check(end(filters, filter) != 0); check(end(filterVariant, filters) != 0)
                    check(end(filterEntry, filterVariant) != 0); check(end(optionsIter, filterEntry) != 0)
                }
                check(end(args, optionsIter) != 0)
                val answer = reply(connection, message, 5000, null)
                    ?: throw SystemServiceUnavailableException("Desktop file portal is unavailable")
                try {
                    val value = iter(); check(iterInit(answer, value) != 0 && argType(value) == 'o'.code)
                    requestPath = readString(value)
                } finally { unref(answer) }
            } finally { unref(message) }
            val started = desktopMonotonicMillis()
            var scanned = 0
            while (true) {
                job?.ensureActive()
                if (desktopMonotonicMillis() - started > 600_000) throw CancellationException("File portal timed out")
                check(read(connection, 100) != 0) { "Desktop file portal disconnected" }
                while (true) {
                    val event = pop(connection) ?: break
                    try {
                        check(++scanned <= 1024) { "Too many portal signals" }
                        if (isSignal(event, "org.freedesktop.portal.Request".cstr.ptr, "Response".cstr.ptr) == 0 ||
                            getPath(event)?.toKString() != requestPath) continue
                        val root = iter(); check(iterInit(event, root) != 0 && argType(root) == 'u'.code)
                        val status = alloc<UIntVar>(); basic(root, status.ptr.reinterpret())
                        completed = true
                        if (status.value == 1u) return@memScoped emptyList<String>()
                        if (status.value != 0u) error("Desktop file portal failed")
                        check(next(root) != 0 && argType(root) == 'a'.code)
                        val dictionary = iter(); recurse(root, dictionary)
                        val paths = mutableListOf<String>()
                        var entries = 0; var found = false
                        while (argType(dictionary) == 'e'.code) {
                            check(++entries <= 64) { "Portal response contains too many fields" }
                            val item = iter(); recurse(dictionary, item)
                            val key = readString(item)
                            if (key == "uris" && next(item) != 0 && argType(item) == 'v'.code) {
                                check(!found) { "Duplicate portal URI list" }; found = true
                                val value = iter(); recurse(item, value)
                                check(argType(value) == 'a'.code)
                                val values = iter(); recurse(value, values)
                                while (argType(values) == 's'.code) {
                                    check(paths.size < 256) { "Portal returned too many files" }
                                    paths.add(portalFilePath(readString(values))); next(values)
                                }
                            }
                            next(dictionary)
                        }
                        check(found) { "Portal response contains no URI list" }
                        check(options.multiple || paths.size <= 1) { "Portal returned multiple files for a single-file request" }
                        return@memScoped paths
                    } finally { unref(event) }
                }
            }
            @Suppress("UNREACHABLE_CODE") emptyList<String>()
        } finally {
            if (!completed && requestPath != null) {
                val message = call("org.freedesktop.portal.Desktop".cstr.ptr, requestPath!!.cstr.ptr,
                    "org.freedesktop.portal.Request".cstr.ptr, "Close".cstr.ptr)
                if (message != null) try { send(connection, message, null); flush(connection) } finally { unref(message) }
            }
            close(connection); unrefConnection(connection)
        }
    } } finally { dlclose(library) }
}
