@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.media
import kotlinx.cinterop.COpaquePointer
internal interface MediaLibrary { fun symbol(name: String): COpaquePointer; fun close() }
internal expect fun openMediaLibrary(): MediaLibrary
