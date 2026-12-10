@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.desktop

import com.mcal.rhi.*
import kotlinx.cinterop.*

internal interface DesktopLibrary : AutoCloseable {
    fun symbol(name: String): COpaquePointer?
}
internal expect fun desktopSdlLibrary(): DesktopLibrary
internal expect fun desktopPrepareSdl(sdl: Sdl)
internal expect fun desktopSurface(sdl: Sdl, window: COpaquePointer): WgpuSurface
internal expect fun desktopThreadId(): ULong
internal expect fun desktopSleep(milliseconds: UInt)
internal expect fun desktopMonotonicMillis(): Long
internal expect fun desktopExecutableDirectory(): String
internal expect fun desktopRuntimePath(directory: String): String
internal expect fun desktopReadResource(path: String): ByteArray
internal expect fun desktopRecoveryBackend(current: WgpuBackend): WgpuBackend
internal expect suspend fun desktopNotify(sdl: Sdl, window: COpaquePointer, title: String, body: String, installed: Boolean)
internal expect fun desktopCloseNotifications(sdl: Sdl, window: COpaquePointer)
internal expect fun desktopNotificationPermission(): com.mcal.platform.PermissionStatus
internal expect fun desktopPickerParent(sdl: Sdl, window: COpaquePointer): String
internal expect suspend fun desktopPickPaths(parent: String, options: com.mcal.platform.FilePickerOptions): List<String>
internal expect fun desktopReleasePickerPaths(paths: List<String>)
