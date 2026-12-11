@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.ios

import com.mcal.io.NativeFiles
import com.mcal.io.RandomAccessSource
import com.mcal.platform.*
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.CoreFoundation.*
import platform.Foundation.*
import platform.CoreServices.UTTypeCreatePreferredIdentifierForTag
import platform.CoreServices.kUTTagClassMIMEType
import platform.UIKit.*
import platform.UniformTypeIdentifiers.UTType
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.posix.*
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A selected provider document is copied to bounded SDK-owned temporary storage. */
internal class IOSDocumentPicker(private val controller: UIViewController) {
    private var closed = false
    private val jobs = mutableSetOf<Job>()
    private var closing = emptyList<Job>()
    private var active = false
    suspend fun pick(options: FilePickerOptions): List<PickedFile> {
        var result: List<PickedFile>? = null
        try {
            return withContext(Dispatchers.Main.immediate) { pickOnOwner(options).also { result = it } }
        } catch (error: Throwable) {
            withContext(NonCancellable) { result?.forEach { try { it.closeAndJoin() } catch (_: Throwable) { } } }
            throw error
        }
    }
    private suspend fun pickOnOwner(options: FilePickerOptions): List<PickedFile> {
        check(!closed && !active) { "A document picker is unavailable or already open" }
        check(controller.view.window != null) { "The iOS window is not visible" }
        require(options.mediaTypes.size <= 32 && options.mediaTypes.all { it.isNotBlank() && '\u0000' !in it })
        active = true
        val job = Job(currentCoroutineContext()[Job]); jobs.add(job)
        val copies = mutableListOf<String>()
        val opened = mutableListOf<PickedFile>()
        var acquired = emptyList<Pair<NSURL, Boolean>>()
        try {
            return withContext(job) {
                val panel = makePicker(options)
                panel.setAllowsMultipleSelection(options.multiple)
                val completed = CompletableDeferred<Unit>()
                val selected = try {
                    suspendCancellableCoroutine<List<NSURL>> { continuation ->
                        val delegate = DocumentDelegate(
                            selected = { urls ->
                                try {
                                    check(urls.size <= 16 && (options.multiple || urls.size <= 1))
                                    val scopes = mutableListOf<Pair<NSURL, Boolean>>()
                                    acquired = scopes
                                    for (url in urls) scopes.add(url to url.startAccessingSecurityScopedResource())
                                    if (continuation.isActive) continuation.resume(urls)
                                } catch (error: Throwable) { if (continuation.isActive) continuation.resumeWithException(error) }
                                finally { completed.complete(Unit) }
                            },
                            cancelled = { if (continuation.isActive) continuation.resume(emptyList()); completed.complete(Unit) },
                        )
                        // Keep the weak UIKit delegate alive through selection/dismissal.
                        delegateOwner = delegate
                        panel.delegate = delegate
                        continuation.invokeOnCancellation {
                            dispatch_async(dispatch_get_main_queue()) {
                                panel.dismissViewControllerAnimated(false) { completed.complete(Unit) }
                            }
                        }
                        try { controller.presentViewController(panel, animated = true, completion = null) }
                        catch (error: Throwable) { completed.complete(Unit); if (continuation.isActive) continuation.resumeWithException(error) }
                    }
                } finally { withContext(NonCancellable) { completed.await() }; delegateOwner = null }
                val sources = selected.map { url ->
                    val path = url.path ?: error("Selected document has no local path")
                    val name = url.lastPathComponent ?: "file"
                    path to name
                }
                withContext(Dispatchers.IO) { copyDocuments(sources.map { it.first }, copies) }
                for ((index, item) in sources.withIndex()) {
                    opened.add(IOSPickedFile(copies[index], item.second, NativeFiles.openRead(copies[index])))
                }
                currentCoroutineContext().ensureActive()
                opened.toList()
            }
        } catch (error: Throwable) {
            withContext(NonCancellable) { opened.forEach { try { it.closeAndJoin() } catch (_: Throwable) { } } }
            copies.forEach { remove(it) }
            throw error
        } finally {
            acquired.forEach { (url, started) -> if (started) url.stopAccessingSecurityScopedResource() }
            jobs.remove(job); job.complete(); active = false
        }
    }
    private var delegateOwner: DocumentDelegate? = null
    fun close() {
        if (closed) return
        closed = true; closing = jobs.toList(); closing.forEach { it.cancel() }
    }
    suspend fun awaitClosed() { closing.joinAll() }
}

private class DocumentDelegate(
    private val selected: (List<NSURL>) -> Unit,
    private val cancelled: () -> Unit,
) : NSObject(), UIDocumentPickerDelegateProtocol {
    @ObjCSignatureOverride
    override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
        selected(didPickDocumentsAtURLs.map { it as NSURL })
    }
    override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) { cancelled() }
}

private fun makePicker(options: FilePickerOptions): UIDocumentPickerViewController {
    val version = NSProcessInfo.processInfo.operatingSystemVersion.useContents { majorVersion }
    val identifiers = if (options.mediaTypes.isEmpty()) listOf("public.data") else options.mediaTypes.map(::utiForMime)
    return if (version >= 14) {
        val types = identifiers.map { UTType.typeWithIdentifier(it) ?: throw SystemServiceUnavailableException("Unknown iOS file type: $it") }
        UIDocumentPickerViewController(forOpeningContentTypes = types, asCopy = true)
    } else UIDocumentPickerViewController(documentTypes = identifiers, inMode = UIDocumentPickerMode.UIDocumentPickerModeImport)
}

private fun utiForMime(mime: String): String {
    val wildcard = when (mime.lowercase()) {
        "image/*" -> "public.image"; "audio/*" -> "public.audio"; "video/*" -> "public.movie"; "text/*" -> "public.text"
        else -> null
    }
    if (wildcard != null) return wildcard
    return memScoped {
        val value = checkNotNull(CFStringCreateWithCString(null, mime, kCFStringEncodingUTF8))
        try {
            val identifier = UTTypeCreatePreferredIdentifierForTag(kUTTagClassMIMEType, value, null)
                ?: throw SystemServiceUnavailableException("No iOS file type for $mime")
            try {
                val buffer = allocArray<ByteVar>(4096)
                check(CFStringGetCString(identifier, buffer, 4096, kCFStringEncodingUTF8))
                buffer.toKString()
            } finally { CFRelease(identifier) }
        } finally { CFRelease(value) }
    }
}

private suspend fun copyDocuments(paths: List<String>, copies: MutableList<String>) {
    var total = 0L
    val buffer = ByteArray(64 * 1024)
    for (path in paths) {
        currentCoroutineContext().ensureActive()
        val input = checkNotNull(fopen(path, "rb")) { "Cannot read selected document" }
        try {
            val output = memScoped {
                val name = (NSTemporaryDirectory() + "nativekit-document-XXXXXX").cstr.getPointer(this)
                val descriptor = mkstemp(name); check(descriptor >= 0) { "Cannot create temporary document" }
                val destination = name.toKString(); copies.add(destination)
                fdopen(descriptor, "wb") ?: run { close(descriptor); error("Cannot open temporary document") }
            }
            try {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = buffer.usePinned { fread(it.addressOf(0), 1u, buffer.size.toULong(), input).toInt() }
                    if (count == 0) { check(feof(input) != 0) { "Cannot read selected document" }; break }
                    total += count; check(total <= 256L * 1024 * 1024) { "Selected documents exceed their byte limit" }
                    buffer.usePinned { check(fwrite(it.addressOf(0), 1u, count.toULong(), output).toInt() == count) }
                }
            } finally { fclose(output) }
        } finally { fclose(input) }
    }
}

private class IOSPickedFile(private val path: String, override val name: String,
    private val source: RandomAccessSource) : PickedFile, RandomAccessSource by source {
    override val mediaType: String? = null
    override suspend fun close() { try { source.closeAndJoin() } finally { remove(path) } }
    override suspend fun closeAndJoin() { close() }
}
