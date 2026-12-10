@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.desktop

import com.mcal.platform.*
import com.mcal.io.NativeFiles
import com.mcal.io.RandomAccessSource
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

internal class DesktopServices(private val sdl: Sdl, private val scope: CoroutineScope) : SystemServices by UnavailableSystemServices {
    private var closed = false
    private var opening = 0
    private val drops = Channel<PickedFile>(32, onUndeliveredElement = { file ->
        scope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { file.closeAndJoin() } }
    })
    override val droppedFiles = drops.receiveAsFlow()
    fun close() { if (!closed) { closed = true; drops.cancel() } }
    fun drop(path: String) {
        if (closed || opening >= 32) return
        opening++
        scope.launch {
            var file: PickedFile? = null
            try {
                val source = NativeFiles.openRead(path)
                val picked = DesktopPickedFile(path.replace('\\', '/').substringAfterLast('/'), source)
                file = picked
                if (!closed && drops.trySend(picked).isSuccess) file = null
            } catch (_: CancellationException) {
                // The finally block releases an open source before window shutdown completes.
            } catch (_: Exception) {
                // A dropped path may have disappeared or may not identify a readable file.
            } finally {
                try { withContext(NonCancellable) { file?.closeAndJoin() } }
                finally { opening-- }
            }
        }
    }
    override fun openUrl(url: String) = memScoped {
        check(!closed) { "Window is closed" }
        require(url.isNotBlank() && '\u0000' !in url) { "Invalid URL" }
        check(sdl.openUrl(url.cstr.ptr) == 0) { sdl.message() }
    }
    override suspend fun notify(notification: SystemNotification) {
        check(!closed) { "Window is closed" }
        desktopNotify(notification.title, notification.body)
    }
    override suspend fun requestPermission(permission: SystemPermission): PermissionStatus {
        check(!closed) { "Window is closed" }
        return desktopNotificationPermission()
    }
}

private class DesktopPickedFile(override val name: String, private val source: RandomAccessSource) :
    PickedFile, RandomAccessSource by source {
    override val mediaType: String? = null
}
