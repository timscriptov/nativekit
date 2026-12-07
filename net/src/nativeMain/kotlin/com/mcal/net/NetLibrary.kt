@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.net
import kotlinx.cinterop.COpaquePointer
internal interface NetLibrary { fun symbol(name: String): COpaquePointer; fun close() }
internal expect fun openNetLibrary(): NetLibrary
