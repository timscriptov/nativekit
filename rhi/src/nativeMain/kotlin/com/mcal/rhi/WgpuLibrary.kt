package com.mcal.rhi

import kotlinx.cinterop.COpaquePointer

internal expect class WgpuLibrary {
    fun symbol(name: String): COpaquePointer
    fun close()
    companion object { fun open(path: String?): WgpuLibrary }
}
