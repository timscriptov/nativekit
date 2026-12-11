@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, com.mcal.webview.WebViewHostApi::class)
package com.mcal.platform.linux

import com.mcal.platform.gtk.*
import kotlinx.cinterop.*
import com.mcal.webview.WebViewNativeHelper
import com.mcal.webview.WebViewUnsupportedException
import com.mcal.platform.desktop.*
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

internal data class GtkSurface(val kind: Int, val display: ULong, val window: ULong, val generation: ULong)
internal data class GtkSize(val width: Int, val height: Int, val drawableWidth: Int, val drawableHeight: Int,
    val scale: Float, val x: Int, val y: Int, val originKnown: Boolean, val visible: Boolean, val focused: Boolean)
internal data class GtkEvent(val type: Int, val action: Int, val kind: Int, val button: Int, val modifiers: UInt,
    val flags: UInt, val keyval: Int, val hardware: Int, val time: UInt, val device: Long, val contact: Long,
    val session: ULong, val token: ULong, val x: Float, val y: Float, val dx: Float, val dy: Float, val pressure: Float,
    val caret: Int, val offset: Int, val count: Int, val error: Int, val text: String?)

internal class GtkNative private constructor(private val api: GtkFunctions, internal val pointer: CPointer<cnames.structs.nk_gtk_host>, val surface: GtkSurface, val overlay: ULong) {
    private var released = false
    fun checkStatus(status: Int) { if (status != 0) error("GTK host error $status: ${api.last_error()?.toKString().orEmpty()}") }
    fun wake() { api.wake(pointer) }
    fun pump() { val result = api.pump(pointer); if (result < 0) checkStatus(result) }
    fun size(): GtkSize = memScoped {
        val value = alloc<nk_gtk_size>(); checkStatus(api.size(pointer, value.ptr))
        GtkSize(value.logical_width, value.logical_height, value.drawable_width, value.drawable_height,
            value.scale.toFloat().coerceAtLeast(1f), value.origin_x, value.origin_y, value.origin_known != 0,
            value.visible != 0, value.focused != 0)
    }
    fun poll(): GtkEvent? = memScoped {
        val value = alloc<nk_gtk_event>()
        val status = api.poll(pointer, value.ptr)
        if (status == 0) return@memScoped null
        if (status != 1) checkStatus(status)
        try {
            if (value.type == 0u) return@memScoped null
            val length = value.text_length.toInt()
            require(length in 0..65536)
            check(value.text != null || length == 0) { "GTK event payload is missing" }
            val text = value.text?.readBytes(length)?.decodeToString(throwOnInvalidSequence = true)
            GtkEvent(value.type.toInt(), value.action.toInt(), value.kind.toInt(), value.button.toInt(), value.modifiers,
                value.flags, value.keyval.toInt(), value.hardware_keycode.toInt(), value.time_ms,
                value.device.toLong(), value.contact.toLong(), value.session, value.token,
                value.x.toFloat(), value.y.toFloat(), value.dx.toFloat(), value.dy.toFloat(), value.pressure.toFloat(),
                value.caret, value.offset, value.count, value.error, text)
        } finally { api.event_clear(value.ptr) }
    }
    fun releaseSurface() {
        if (!released) { checkStatus(api.renderer_release(pointer, surface.generation)); released = true }
    }
    fun close(): Boolean {
        check(released) { "GTK renderer surface is still attached" }
        checkStatus(api.close(pointer))
        return finished()
    }
    fun finished(): Boolean {
        val result = api.finished(pointer)
        if (result < 0) checkStatus(result)
        return result == 1
    }
    fun unref() { synchronized(gtkTableLock) { gtkTables.remove(pointer.rawValue.toLong()) }; api.unref(pointer) }
    companion object {
        fun prepare(options: LinuxWindowOptions, requireWebKit: Boolean): GtkNative? = memScoped {
            val runtime = options.runtimePath ?: desktopRuntimePath(desktopExecutableDirectory())
            val directory = runtime.replace('\\', '/').substringBeforeLast('/', ".")
            val api = try { GtkFunctions(WebViewNativeHelper.open(directory, requireGtk = true)) }
                catch (_: WebViewUnsupportedException) { return@memScoped null }
            synchronized(gtkTableLock) { check(gtkTables.size < 64) { "GTK native host budget exceeded" } }
            val probe = alloc<nk_gtk_probe>()
            if (api.abi_version() != 1u || api.probe(probe.ptr) != 0 || probe.abi_version != 1u ||
                probe.gtk_ready == 0 || probe.rgba_visual == 0 || probe.renderer_native == 0 || probe.overlay_native == 0 ||
                (requireWebKit && probe.webkit_ready == 0)) return@memScoped null
            val host = api.create(options.title.cstr.ptr, options.width, options.height, 0) ?: return@memScoped null
            var generation = 0uL
            var accepted = false
            try {
                if (api.realize(host) != 0) return@memScoped null
                val value = alloc<nk_gtk_surface>()
                if (api.renderer_acquire(host, value.ptr) != 0) return@memScoped null
                generation = value.generation
                val overlay = api.webview_container(host).toULong()
                if (overlay == 0uL || value.display == 0uL || value.window == 0uL || value.generation == 0uL ||
                    value.kind.toInt() !in 1..2) return@memScoped null
                val surface = GtkSurface(value.kind.toInt(), value.display.toULong(), value.window.toULong(), value.generation)
                synchronized(gtkTableLock) {
                    check(gtkTables.size < 64) { "GTK native host budget exceeded" }
                    check(host.rawValue.toLong() !in gtkTables) { "GTK native host is already registered" }
                    gtkTables[host.rawValue.toLong()] = api
                }
                accepted = true
                return@memScoped GtkNative(api, host, surface, overlay)
            } finally {
                if (!accepted) {
                    if (generation != 0uL) check(api.renderer_release(host, generation) == 0) { "Cannot release GTK probe surface" }
                    check(api.close(host) == 0) { "Cannot close GTK probe window" }
                    while (true) {
                        val finished = api.finished(host)
                        check(finished >= 0) { "Cannot finish GTK probe window" }
                        if (finished == 1) break
                        check(api.pump(host) >= 0); platform.posix.usleep(1000u)
                    }
                    api.unref(host)
                }
            }
        }
    }
}

// Forwarders intentionally shadow header declarations at remaining GTK host call sites.
// A host never dispatches into a table selected for a different native library.
private typealias GtkHostPointer = CPointer<cnames.structs.nk_gtk_host>?
private class GtkFunctions(helper: WebViewNativeHelper) {
    val last_error = helper.symbol("nk_gtk_host_last_error").reinterpret<CFunction<() -> CPointer<ByteVar>?>>()
    val probe = helper.symbol("nk_gtk_host_probe").reinterpret<CFunction<(CPointer<nk_gtk_probe>?) -> Int>>()
    val create = helper.symbol("nk_gtk_host_create").reinterpret<CFunction<(CPointer<ByteVar>?, Int, Int, Int) -> GtkHostPointer>>()
    val realize = helper.symbol("nk_gtk_host_realize").reinterpret<CFunction<(GtkHostPointer) -> Int>>()
    val webview_container = helper.symbol("nk_gtk_host_webview_container").reinterpret<CFunction<(GtkHostPointer) -> ULong>>()
    val renderer_acquire = helper.symbol("nk_gtk_host_renderer_acquire").reinterpret<CFunction<(GtkHostPointer, CPointer<nk_gtk_surface>?) -> Int>>()
    val renderer_release = helper.symbol("nk_gtk_host_renderer_release").reinterpret<CFunction<(GtkHostPointer, ULong) -> Int>>()
    val size = helper.symbol("nk_gtk_host_size").reinterpret<CFunction<(GtkHostPointer, CPointer<nk_gtk_size>?) -> Int>>()
    val poll = helper.symbol("nk_gtk_host_poll").reinterpret<CFunction<(GtkHostPointer, CPointer<nk_gtk_event>?) -> Int>>()
    val pump = helper.symbol("nk_gtk_host_pump").reinterpret<CFunction<(GtkHostPointer) -> Int>>()
    val set_title = helper.symbol("nk_gtk_host_set_title").reinterpret<CFunction<(GtkHostPointer, CPointer<ByteVar>?) -> Int>>()
    val set_visible = helper.symbol("nk_gtk_host_set_visible").reinterpret<CFunction<(GtkHostPointer, Int) -> Int>>()
    val set_fullscreen = helper.symbol("nk_gtk_host_set_fullscreen").reinterpret<CFunction<(GtkHostPointer, Int) -> Int>>()
    val set_cursor = helper.symbol("nk_gtk_host_set_cursor").reinterpret<CFunction<(GtkHostPointer, CPointer<ByteVar>?) -> Int>>()
    val focus_renderer = helper.symbol("nk_gtk_host_focus_renderer").reinterpret<CFunction<(GtkHostPointer) -> Int>>()
    val ime_start = helper.symbol("nk_gtk_host_ime_start").reinterpret<CFunction<(GtkHostPointer, Int, UInt) -> ULong>>()
    val ime_stop = helper.symbol("nk_gtk_host_ime_stop").reinterpret<CFunction<(GtkHostPointer, ULong) -> Int>>()
    val ime_reset = helper.symbol("nk_gtk_host_ime_reset").reinterpret<CFunction<(GtkHostPointer, ULong) -> Int>>()
    val ime_caret = helper.symbol("nk_gtk_host_ime_caret").reinterpret<CFunction<(GtkHostPointer, ULong, Double, Double, Double, Double) -> Int>>()
    val ime_surrounding = helper.symbol("nk_gtk_host_ime_surrounding").reinterpret<CFunction<(GtkHostPointer, ULong, CPointer<ByteVar>?, UInt, UInt, UInt) -> Int>>()
    val clipboard_set = helper.symbol("nk_gtk_host_clipboard_set").reinterpret<CFunction<(GtkHostPointer, CPointer<ByteVar>?, UInt, Int) -> Int>>()
    val clipboard_request = helper.symbol("nk_gtk_host_clipboard_request").reinterpret<CFunction<(GtkHostPointer, ULong, Int) -> Int>>()
    val parent_request = helper.symbol("nk_gtk_host_parent_request").reinterpret<CFunction<(GtkHostPointer, ULong) -> Int>>()
    val ref = helper.symbol("nk_gtk_host_ref").reinterpret<CFunction<(GtkHostPointer) -> Unit>>()
    val unref = helper.symbol("nk_gtk_host_unref").reinterpret<CFunction<(GtkHostPointer) -> Unit>>()
    val wake = helper.symbol("nk_gtk_host_wake").reinterpret<CFunction<(GtkHostPointer) -> Unit>>()
    val close = helper.symbol("nk_gtk_host_close").reinterpret<CFunction<(GtkHostPointer) -> Int>>()
    val finished = helper.symbol("nk_gtk_host_finished").reinterpret<CFunction<(GtkHostPointer) -> Int>>()
    val abi_version = helper.symbol("nk_gtk_host_abi_version").reinterpret<CFunction<() -> UInt>>()
    val event_clear = helper.symbol("nk_gtk_event_clear").reinterpret<CFunction<(CPointer<nk_gtk_event>?) -> Unit>>()
}
private val gtkTableLock = SynchronizedObject()
private val gtkTables = LinkedHashMap<Long, GtkFunctions>()
private fun gtkTable(host: CPointer<cnames.structs.nk_gtk_host>): GtkFunctions = synchronized(gtkTableLock) {
    gtkTables[host.rawValue.toLong()] ?: error("GTK host has no registered native helper")
}
internal fun nk_gtk_host_set_visible(host: CPointer<cnames.structs.nk_gtk_host>, visible: Int): Int = memScoped { gtkTable(host).set_visible(host, visible) }
internal fun nk_gtk_host_set_title(host: CPointer<cnames.structs.nk_gtk_host>, title: String): Int = memScoped { gtkTable(host).set_title(host, title.cstr.ptr) }
internal fun nk_gtk_host_set_fullscreen(host: CPointer<cnames.structs.nk_gtk_host>, fullscreen: Int): Int = memScoped { gtkTable(host).set_fullscreen(host, fullscreen) }
internal fun nk_gtk_host_set_cursor(host: CPointer<cnames.structs.nk_gtk_host>, name: String?): Int = memScoped { gtkTable(host).set_cursor(host, name?.cstr?.ptr) }
internal fun nk_gtk_host_focus_renderer(host: CPointer<cnames.structs.nk_gtk_host>): Int = memScoped { gtkTable(host).focus_renderer(host) }
internal fun nk_gtk_host_ime_start(host: CPointer<cnames.structs.nk_gtk_host>, purpose: Int, hints: UInt): ULong = memScoped { gtkTable(host).ime_start(host, purpose, hints) }
internal fun nk_gtk_host_ime_stop(host: CPointer<cnames.structs.nk_gtk_host>, session: ULong): Int = memScoped { gtkTable(host).ime_stop(host, session) }
internal fun nk_gtk_host_ime_reset(host: CPointer<cnames.structs.nk_gtk_host>, session: ULong): Int = memScoped { gtkTable(host).ime_reset(host, session) }
internal fun nk_gtk_host_ime_caret(host: CPointer<cnames.structs.nk_gtk_host>, session: ULong, x: Double, y: Double, width: Double, height: Double): Int = memScoped { gtkTable(host).ime_caret(host, session, x, y, width, height) }
internal fun nk_gtk_host_ime_surrounding(host: CPointer<cnames.structs.nk_gtk_host>, session: ULong, text: String, length: UInt, start: UInt, end: UInt): Int = memScoped { gtkTable(host).ime_surrounding(host, session, text.cstr.ptr, length, start, end) }
internal fun nk_gtk_host_clipboard_set(host: CPointer<cnames.structs.nk_gtk_host>, text: String, length: UInt, primary: Int): Int = memScoped { gtkTable(host).clipboard_set(host, text.cstr.ptr, length, primary) }
internal fun nk_gtk_host_clipboard_request(host: CPointer<cnames.structs.nk_gtk_host>, token: ULong, primary: Int): Int = memScoped { gtkTable(host).clipboard_request(host, token, primary) }
internal fun nk_gtk_host_parent_request(host: CPointer<cnames.structs.nk_gtk_host>, token: ULong): Int = memScoped { gtkTable(host).parent_request(host, token) }
