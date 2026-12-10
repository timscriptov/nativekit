@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.desktop

import com.mcal.platform.*
import kotlinx.cinterop.*

internal class DesktopServices(private val sdl: Sdl) : SystemServices by UnavailableSystemServices {
    private var closed = false
    fun close() { closed = true }
    override fun openUrl(url: String) = memScoped {
        check(!closed) { "Window is closed" }
        require(url.isNotBlank() && '\u0000' !in url) { "Invalid URL" }
        check(sdl.openUrl(url.cstr.ptr) == 0) { sdl.message() }
    }
}
