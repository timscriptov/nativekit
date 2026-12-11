@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.desktop

import com.mcal.platform.FilePickerOptions
import com.mcal.platform.SystemServiceUnavailableException
import kotlinx.coroutines.*
import platform.AppKit.NSModalResponseOK
import platform.AppKit.NSOpenPanel
import platform.Foundation.NSURL
import platform.UniformTypeIdentifiers.UTType
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val access = mutableMapOf<String, Pair<NSURL, Boolean>>()
internal actual fun desktopReleasePickerPaths(paths: List<String>) {
    paths.forEach { path -> access.remove(path)?.let { (url, started) -> if (started) url.stopAccessingSecurityScopedResource() } }
}

/** AppKit owns the panel until its completion callback, including cancellation. */
internal actual suspend fun desktopPickPaths(parent: String, options: FilePickerOptions): List<String> {
    require(options.mediaTypes.size <= 32 && options.mediaTypes.all { it.isNotBlank() && '\u0000' !in it })
    val panel = NSOpenPanel.openPanel()
    panel.setCanChooseFiles(true)
    panel.setCanChooseDirectories(false)
    panel.setAllowsMultipleSelection(options.multiple)
    if (options.mediaTypes.isNotEmpty()) {
        val types = options.mediaTypes.map { mime ->
            val wildcard = when (mime.lowercase()) {
                "image/*" -> "public.image"
                "audio/*" -> "public.audio"
                "video/*" -> "public.movie"
                "text/*" -> "public.text"
                else -> null
            }
            (if (wildcard != null) UTType.typeWithIdentifier(wildcard) else UTType.typeWithMIMEType(mime))
                ?: throw SystemServiceUnavailableException("macOS has no file type for $mime")
        }
        panel.setAllowedContentTypes(types)
    }
    val finished = CompletableDeferred<Unit>()
    val acquired = mutableListOf<String>()
    var transferred = false
    try {
        val selected = suspendCancellableCoroutine<List<String>> { continuation ->
            continuation.invokeOnCancellation { dispatch_async(dispatch_get_main_queue()) { panel.cancel(null) } }
            try {
                panel.beginWithCompletionHandler { result ->
                    try {
                        if (continuation.isActive) {
                            if (result != NSModalResponseOK) continuation.resume(emptyList())
                            else {
                                val paths = panel.URLs.map { value ->
                                    val url = value as NSURL
                                    val path = url.path ?: error("Selected macOS URL has no file path")
                                    check(path !in access) { "Duplicate selected macOS path" }
                                    access[path] = url to url.startAccessingSecurityScopedResource(); acquired.add(path)
                                    path
                                }
                                check(paths.size <= 256 && (options.multiple || paths.size <= 1))
                                continuation.resume(paths)
                            }
                        }
                    } catch (error: Throwable) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    } finally { finished.complete(Unit) }
                }
            } catch (error: Throwable) { finished.complete(Unit); if (continuation.isActive) continuation.resumeWithException(error) }
        }
        transferred = true
        return selected
    } finally {
        withContext(NonCancellable) { finished.await() }
        if (!transferred) desktopReleasePickerPaths(acquired)
    }
}
