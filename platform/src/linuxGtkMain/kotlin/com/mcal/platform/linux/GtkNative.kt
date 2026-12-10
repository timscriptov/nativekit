@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.linux

import com.mcal.platform.gtk.*
import kotlinx.cinterop.*

internal data class GtkSurface(val kind: Int, val display: ULong, val window: ULong, val generation: ULong)
internal data class GtkSize(val width: Int, val height: Int, val drawableWidth: Int, val drawableHeight: Int,
    val scale: Float, val x: Int, val y: Int, val originKnown: Boolean, val visible: Boolean, val focused: Boolean)
internal data class GtkEvent(val type: Int, val action: Int, val kind: Int, val button: Int, val modifiers: UInt,
    val flags: UInt, val keyval: Int, val hardware: Int, val time: UInt, val device: Long, val contact: Long,
    val session: ULong, val token: ULong, val x: Float, val y: Float, val dx: Float, val dy: Float, val pressure: Float,
    val caret: Int, val offset: Int, val count: Int, val error: Int, val text: String?)

internal class GtkNative private constructor(internal val pointer: CPointer<cnames.structs.nk_gtk_host>, val surface: GtkSurface, val overlay: ULong) {
    private var released = false
    fun checkStatus(status: Int) { if (status != 0) error("GTK host error $status: ${nk_gtk_host_last_error()?.toKString().orEmpty()}") }
    fun wake() { nk_gtk_host_wake(pointer) }
    fun pump() { val result = nk_gtk_host_pump(pointer); if (result < 0) checkStatus(result) }
    fun size(): GtkSize = memScoped {
        val value = alloc<nk_gtk_size>(); checkStatus(nk_gtk_host_size(pointer, value.ptr))
        GtkSize(value.logical_width, value.logical_height, value.drawable_width, value.drawable_height,
            value.scale.toFloat().coerceAtLeast(1f), value.origin_x, value.origin_y, value.origin_known != 0,
            value.visible != 0, value.focused != 0)
    }
    fun poll(): GtkEvent? = memScoped {
        val value = alloc<nk_gtk_event>()
        val status = nk_gtk_host_poll(pointer, value.ptr)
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
        } finally { nk_gtk_event_clear(value.ptr) }
    }
    fun releaseSurface() {
        if (!released) { checkStatus(nk_gtk_host_renderer_release(pointer, surface.generation)); released = true }
    }
    fun close(): Boolean {
        check(released) { "GTK renderer surface is still attached" }
        checkStatus(nk_gtk_host_close(pointer))
        return finished()
    }
    fun finished(): Boolean {
        val result = nk_gtk_host_finished(pointer)
        if (result < 0) checkStatus(result)
        return result == 1
    }
    fun unref() { nk_gtk_host_unref(pointer) }
    companion object {
        fun prepare(options: LinuxWindowOptions, requireWebKit: Boolean): GtkNative? = memScoped {
            val probe = alloc<nk_gtk_probe>()
            if (nk_gtk_host_abi_version() != 1u || nk_gtk_host_probe(probe.ptr) != 0 || probe.abi_version != 1u ||
                probe.gtk_ready == 0 || probe.rgba_visual == 0 || probe.renderer_native == 0 || probe.overlay_native == 0 ||
                (requireWebKit && probe.webkit_ready == 0)) return@memScoped null
            val host = nk_gtk_host_create(options.title, options.width, options.height, 0) ?: return@memScoped null
            var generation = 0uL
            var accepted = false
            try {
                if (nk_gtk_host_realize(host) != 0) return@memScoped null
                val value = alloc<nk_gtk_surface>()
                if (nk_gtk_host_renderer_acquire(host, value.ptr) != 0) return@memScoped null
                generation = value.generation
                val overlay = nk_gtk_host_webview_container(host).toULong()
                if (overlay == 0uL || value.display == 0uL || value.window == 0uL || value.generation == 0uL ||
                    value.kind.toInt() !in 1..2) return@memScoped null
                val surface = GtkSurface(value.kind.toInt(), value.display.toULong(), value.window.toULong(), value.generation)
                accepted = true
                return@memScoped GtkNative(host, surface, overlay)
            } finally {
                if (!accepted) {
                    if (generation != 0uL) check(nk_gtk_host_renderer_release(host, generation) == 0) { "Cannot release GTK probe surface" }
                    check(nk_gtk_host_close(host) == 0) { "Cannot close GTK probe window" }
                    while (true) {
                        val finished = nk_gtk_host_finished(host)
                        check(finished >= 0) { "Cannot finish GTK probe window" }
                        if (finished == 1) break
                        check(nk_gtk_host_pump(host) >= 0); platform.posix.usleep(1000u)
                    }
                    nk_gtk_host_unref(host)
                }
            }
        }
    }
}
