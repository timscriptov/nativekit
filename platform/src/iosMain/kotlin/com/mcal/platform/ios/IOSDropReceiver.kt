@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
package com.mcal.platform.ios

import com.mcal.io.NativeFiles
import com.mcal.io.RandomAccessSource
import com.mcal.platform.PickedFile
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.Foundation.*
import platform.UIKit.*
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.posix.*
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong

/** Item providers are requested during the drop callback and copied before their temporary URLs expire. */
internal class IOSDropReceiver(private val view: UIView) {
    private class Batch(var remaining: Int) {
        val cancelled = AtomicInt(0)
        val bytes = AtomicLong(0)
        val finished = CompletableDeferred<Unit>()
        val progress = mutableListOf<NSProgress>()
    }
    private val queue = Channel<PickedFile>(32, onUndeliveredElement = { (it as IOSDroppedFile).disposeUndelivered() })
    val files = queue.receiveAsFlow()
    private val batches = mutableSetOf<Batch>()
    private var closing = emptyList<Batch>()
    private var closed = false
    private val delegate = DropDelegate(this)
    private val interaction = UIDropInteraction(delegate)
    init { view.addInteraction(interaction) }
    fun accepts(session: UIDropSessionProtocol): Boolean = !closed && batches.size < 2 &&
        session.items.isNotEmpty() && session.items.size <= 16 && session.items.all {
            (it as UIDragItem).itemProvider.hasItemConformingToTypeIdentifier("public.data")
        }
    fun deliver(session: UIDropSessionProtocol) {
        if (!accepts(session)) return
        val items = session.items.map { it as UIDragItem }
        val batch = Batch(items.size); batches.add(batch)
        for (item in items) {
            val provider = item.itemProvider
            val name = provider.suggestedName ?: "file"
            try {
                val progress = provider.loadFileRepresentationForTypeIdentifier("public.data") { url, _ ->
                    var path: String? = null
                    try {
                        if (url != null && batch.cancelled.load() == 0) path = copyDrop(url, batch.cancelled, batch.bytes)
                    } catch (_: Throwable) { /* An unreadable provider item is not delivered. */ }
                    val copied = path
                    dispatch_async(dispatch_get_main_queue()) { complete(batch, copied, name) }
                }
                if (progress != null) batch.progress.add(progress)
            } catch (_: Throwable) { complete(batch, null, name) }
        }
    }
    private fun complete(batch: Batch, path: String?, name: String) {
        if (path != null) {
            val file = IOSDroppedFile(path, name)
            if (closed || batch.cancelled.load() != 0 || queue.trySend(file).isFailure) file.disposeUndelivered()
        }
        batch.remaining--
        if (batch.remaining == 0) { batches.remove(batch); batch.finished.complete(Unit) }
    }
    fun close() {
        if (closed) return
        closed = true; view.removeInteraction(interaction); queue.cancel()
        closing = batches.toList()
        closing.forEach { batch -> batch.cancelled.store(1); batch.progress.forEach { it.cancel() } }
    }
    suspend fun awaitClosed() { closing.forEach { it.finished.await() } }
}

private class DropDelegate(private val owner: IOSDropReceiver) : NSObject(), UIDropInteractionDelegateProtocol {
    @ObjCSignatureOverride
    override fun dropInteraction(interaction: UIDropInteraction, canHandleSession: UIDropSessionProtocol): Boolean = owner.accepts(canHandleSession)
    @ObjCSignatureOverride
    override fun dropInteraction(interaction: UIDropInteraction, sessionDidUpdate: UIDropSessionProtocol): UIDropProposal =
        UIDropProposal(if (owner.accepts(sessionDidUpdate)) UIDropOperationCopy else UIDropOperationCancel)
    @ObjCSignatureOverride
    override fun dropInteraction(interaction: UIDropInteraction, performDrop: UIDropSessionProtocol) { owner.deliver(performDrop) }
}

private fun copyDrop(url: NSURL, cancelled: AtomicInt, total: AtomicLong): String {
    val source = url.path ?: error("Drop provider returned no file path")
    val input = checkNotNull(fopen(source, "rb")) { "Cannot read dropped file" }
    var destination: String? = null
    try {
        val output = memScoped {
            val name = (NSTemporaryDirectory() + "nativekit-drop-XXXXXX").cstr.getPointer(this)
            val fd = mkstemp(name); check(fd >= 0)
            destination = name.toKString()
            fdopen(fd, "wb") ?: run { close(fd); error("Cannot open dropped file copy") }
        }
        try {
            val buffer = ByteArray(64 * 1024)
            while (true) {
                check(cancelled.load() == 0) { "Drop cancelled" }
                val count = buffer.usePinned { fread(it.addressOf(0), 1u, buffer.size.toULong(), input).toInt() }
                if (count == 0) { check(feof(input) != 0); break }
                check(total.fetchAndAdd(count.toLong()) + count <= 256L * 1024 * 1024) { "Dropped files exceed their byte limit" }
                buffer.usePinned { check(fwrite(it.addressOf(0), 1u, count.toULong(), output).toInt() == count) }
            }
        } finally { fclose(output) }
        return checkNotNull(destination).also { destination = null }
    } finally { fclose(input); destination?.let { remove(it) } }
}

private class IOSDroppedFile(private val path: String, override val name: String) : PickedFile {
    override val mediaType: String? = null
    private val mutex = Mutex()
    private var source: RandomAccessSource? = null
    private var closed = false
    fun disposeUndelivered() { closed = true; remove(path) }
    private suspend fun source(): RandomAccessSource {
        check(!closed) { "File is closed" }
        return source ?: NativeFiles.openRead(path).also { source = it }
    }
    override suspend fun size(): Long = mutex.withLock { source().size() }
    override suspend fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int): Int =
        mutex.withLock { source().readAt(position, destination, offset, length) }
    override suspend fun close() = withContext(NonCancellable) {
        mutex.withLock {
            if (!closed) {
                closed = true
                try { source?.closeAndJoin() } finally { source = null; remove(path) }
            }
        }
    }
}
