@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.desktop

import com.mcal.platform.*
import com.mcal.io.NativeFiles
import com.mcal.io.RandomAccessSource
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlin.coroutines.ContinuationInterceptor

internal class DesktopServices(private val sdl: Sdl, private val scope: CoroutineScope,
    private val nativeWindow: COpaquePointer) : SystemServices by UnavailableSystemServices {
    private var closed = false
    private var opening = 0
    private var notificationInstalled = false
    private val pickers = mutableSetOf<Job>()
    private val notifications = mutableSetOf<Job>()
    val hasPendingServices: Boolean get() = pickers.isNotEmpty() || notifications.isNotEmpty()
    private val drops = Channel<PickedFile>(32, onUndeliveredElement = { file ->
        scope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { file.closeAndJoin() } }
    })
    override val droppedFiles = drops.receiveAsFlow()
    fun close() {
        if (!closed) {
            closed = true; pickers.toList().forEach { it.cancel() }; notifications.toList().forEach { it.cancel() }; drops.cancel()
            if (notificationInstalled) desktopCloseNotifications(sdl, nativeWindow)
        }
    }
    override suspend fun pickFiles(options: FilePickerOptions): List<PickedFile> {
        var result: List<PickedFile>? = null
        try {
            return withContext(checkNotNull(scope.coroutineContext[ContinuationInterceptor])) {
                pickOnOwner(options).also { result = it }
            }
        } catch (error: Throwable) {
            withContext(NonCancellable) { result?.forEach { try { it.closeAndJoin() } catch (_: Throwable) { } } }
            throw error
        }
    }
    private suspend fun pickOnOwner(options: FilePickerOptions): List<PickedFile> {
        check(!closed) { "Window is closed" }
        check(pickers.isEmpty()) { "A file picker is already open" }
        val parent = desktopPickerParent(sdl, nativeWindow)
        val job = Job(currentCoroutineContext()[Job]); pickers.add(job)
        val opened = mutableListOf<PickedFile>()
        var paths = emptyList<String>()
        try {
            return withContext(job) {
                paths = desktopPickPaths(parent, options)
                for (path in paths) {
                    val source = NativeFiles.openRead(path)
                    opened.add(DesktopPickedFile(path.replace('\\', '/').substringAfterLast('/'), source))
                }
                currentCoroutineContext().ensureActive()
                opened.toList()
            }
        } catch (error: Throwable) {
            withContext(NonCancellable) { opened.forEach { try { it.closeAndJoin() } catch (_: Throwable) { } } }
            throw error
        } finally {
            try { desktopReleasePickerPaths(paths) }
            finally { pickers.remove(job); job.complete() }
        }
    }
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
        withContext(checkNotNull(scope.coroutineContext[ContinuationInterceptor])) {
            check(!closed) { "Window is closed" }
            val job = Job(currentCoroutineContext()[Job]); notifications.add(job)
            try {
                withContext(job) { desktopNotify(sdl, nativeWindow, notification.title, notification.body, notificationInstalled) }
                notificationInstalled = true
            } finally { notifications.remove(job); job.complete() }
        }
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
