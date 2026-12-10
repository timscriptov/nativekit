@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.linux

import com.mcal.io.NativeFiles
import com.mcal.io.RandomAccessSource
import com.mcal.platform.*
import com.mcal.platform.desktop.desktopPickPaths
import com.mcal.platform.desktop.linuxNotify
import com.mcal.platform.desktop.portalFilePath
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import platform.posix.*
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext

internal class GtkServices(private val scope: CoroutineScope, private val parent: suspend () -> String) : SystemServices by UnavailableSystemServices {
    private var closed = false
    private var opening = 0
    private val pending = mutableSetOf<Job>()
    private var picker: Job? = null
    val hasPending: Boolean get() = pending.isNotEmpty()
    private val drops = Channel<PickedFile>(32, onUndeliveredElement = { file ->
        scope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { file.closeAndJoin() } }
    })
    override val droppedFiles = drops.receiveAsFlow()
    fun close() { if (!closed) { closed = true; pending.toList().forEach { it.cancel() }; drops.cancel() } }
    fun drop(uri: String) {
        if (closed || opening >= 32) return
        val path = try { portalFilePath(uri) } catch (_: IllegalArgumentException) { return }
        opening++
        scope.launch {
            var file: PickedFile? = null
            try {
                val value = GtkPickedFile(path.substringAfterLast('/'), NativeFiles.openRead(path)); file = value
                if (!closed && drops.trySend(value).isSuccess) file = null
            } catch (_: CancellationException) { } catch (_: Exception) { }
            finally { try { withContext(NonCancellable) { file?.closeAndJoin() } } finally { opening-- } }
        }
    }
    override suspend fun pickFiles(options: FilePickerOptions): List<PickedFile> {
        var result: List<PickedFile>? = null
        try {
            return withContext(checkNotNull(scope.coroutineContext[ContinuationInterceptor])) {
                check(!closed && picker == null) { "A file picker is already active" }
                val job = Job(currentCoroutineContext()[Job]); picker = job; pending.add(job)
                val opened = mutableListOf<PickedFile>()
                try {
                    withContext(job) {
                        for (path in desktopPickPaths(parent(), options))
                            opened.add(GtkPickedFile(path.substringAfterLast('/'), NativeFiles.openRead(path)))
                        currentCoroutineContext().ensureActive(); opened.toList()
                    }.also { result = it }
                } catch (error: Throwable) {
                    withContext(NonCancellable) { opened.forEach { try { it.closeAndJoin() } catch (_: Throwable) { } } }
                    throw error
                } finally { picker = null; pending.remove(job); job.complete() }
            }
        } catch (error: Throwable) {
            withContext(NonCancellable) { result?.forEach { try { it.closeAndJoin() } catch (_: Throwable) { } } }
            throw error
        }
    }
    override suspend fun requestPermission(permission: SystemPermission): PermissionStatus =
        withContext(checkNotNull(scope.coroutineContext[ContinuationInterceptor])) { check(!closed); PermissionStatus.NotDetermined }
    override suspend fun notify(notification: SystemNotification) = withContext(checkNotNull(scope.coroutineContext[ContinuationInterceptor])) {
        check(!closed)
        val job = Job(currentCoroutineContext()[Job]); pending.add(job)
        try { withContext(job) { linuxNotify(notification.title, notification.body) } }
        finally { pending.remove(job); job.complete() }
    }
    override fun openUrl(url: String) = memScoped {
        val dispatcher = checkNotNull(scope.coroutineContext[ContinuationInterceptor]) as CoroutineDispatcher
        check(!dispatcher.isDispatchNeeded(EmptyCoroutineContext)) { "System services belong to the window thread" }
        check(!closed); require(url.isNotBlank() && '\u0000' !in url)
        val library = dlopen("libgio-2.0.so.0", RTLD_NOW or RTLD_LOCAL) ?: error("GIO is unavailable")
        try {
            val open = checkNotNull(dlsym(library, "g_app_info_launch_default_for_uri"))
                .reinterpret<CFunction<(CPointer<ByteVar>, COpaquePointer?, COpaquePointer?) -> Int>>()
            check(open(url.cstr.ptr, null, null) != 0) { "No application can open the URL" }
        } finally { dlclose(library) }
    }
}

private class GtkPickedFile(override val name: String, private val source: RandomAccessSource) :
    PickedFile, RandomAccessSource by source {
    override val mediaType: String? = null
}
