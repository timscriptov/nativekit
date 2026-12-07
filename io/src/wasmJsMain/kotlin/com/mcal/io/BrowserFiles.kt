@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.io

import kotlin.js.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.khronos.webgl.*
import org.w3c.files.Blob

/** A File System Access/OPFS handle granted by the host. This library never opens a permission picker. */
public external interface BrowserFileHandle : JsAny {
    public fun getFile(): Promise<Blob>
    public fun createWritable(options: JsAny): Promise<BrowserFileWriter>
}
public external interface BrowserFileWriter : JsAny {
    public fun seek(position: Double): Promise<JsAny?>
    public fun write(bytes: Int8Array): Promise<JsAny?>
    public fun truncate(size: Double): Promise<JsAny?>
    public fun close(): Promise<JsAny?>
    public fun abort(): Promise<JsAny?>
}

/** Blob reads slice only the requested range. No whole-file ArrayBuffer is retained. */
public object BrowserFiles {
    public fun openRead(blob: Blob): RandomAccessSource = BlobSource(blob)
    public suspend fun openRead(handle: BrowserFileHandle): RandomAccessSource = openRead(handle.getFile().await())
    /** SDK interop: an immutable Blob snapshot, without copying a file into Wasm memory. */
    public suspend fun snapshotBlob(source: RandomAccessSource): Blob? = (source as? BlobSource)?.snapshot()
    /** Closing commits the writer. OpenExisting preserves bytes outside explicitly changed ranges. */
    public suspend fun openWrite(handle: BrowserFileHandle, mode: FileWriteMode = FileWriteMode.CreateOrTruncate): RandomAccessSink {
        val size = if (mode == FileWriteMode.OpenExisting) checkedSize(handle.getFile().await().size.toDouble()) else 0L
        return BrowserSink(handle, newWriter(handle, mode == FileWriteMode.OpenExisting), size)
    }
}

private external interface BlobBytes : JsAny {
    val size: Double
    fun slice(start: Double, end: Double): BlobBytes
    fun arrayBuffer(): Promise<ArrayBuffer>
}
private class BlobSource(blob: Blob) : RandomAccessSource {
    private val lock = Mutex()
    private var blob: BlobBytes? = blob.unsafeCast<BlobBytes>()
    suspend fun snapshot(): Blob = lock.withLock { checkNotNull(blob) { "Blob source is closed" }.unsafeCast<Blob>() }
    override suspend fun size(): Long = lock.withLock { checkedSize(checkNotNull(blob).size) }
    override suspend fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int): Int = lock.withLock {
        val source = checkNotNull(blob) { "Blob source is closed" }
        checkRange(destination.size, offset, length); checkPosition(position, length)
        if (length == 0) return@withLock 0
        val size = checkedSize(source.size)
        if (position >= size) return@withLock -1
        val count = minOf(length.toLong(), size - position).toInt()
        val bytes = Int8Array(source.slice(position.toDouble(), (position + count).toDouble()).arrayBuffer().await())
        check(bytes.length == count) { "Blob returned a truncated range" }
        repeat(count) { destination[offset + it] = bytes[it] }
        count
    }
    override suspend fun close() { withContext(NonCancellable) { lock.withLock { blob = null } } }
}

internal class BrowserSink(private val handle: BrowserFileHandle, writer: BrowserFileWriter, initialSize: Long) : RandomAccessSink {
    private val lock = Mutex()
    private var writer: BrowserFileWriter? = writer
    private var length = initialSize
    override suspend fun size(): Long = lock.withLock { checkNotNull(writer) { "File sink is closed" }; length }
    private suspend fun <T> access(block: suspend (BrowserFileWriter) -> T): T = lock.withLock {
        val active = checkNotNull(writer) { "File sink is closed" }
        try { block(active) }
        catch (error: Throwable) {
            writer = null
            withContext(NonCancellable) {
                try { active.abort().await() } catch (closeError: Throwable) { if (error !== closeError) error.addSuppressed(closeError) }
            }
            throw error
        }
    }
    override suspend fun writeAt(position: Long, source: ByteArray, offset: Int, length: Int) {
        checkRange(source.size, offset, length); checkPosition(position, length); checkBrowserPosition(position + length)
        access { stream ->
            if (length != 0) {
                stream.seek(position.toDouble()).await()
                var done = 0
                while (done < length) {
                    currentCoroutineContext().ensureActive()
                    val count = minOf(length - done, 64 * 1024)
                    val chunk = Int8Array(count)
                    repeat(count) { chunk[it] = source[offset + done + it] }
                    stream.write(chunk).await()
                    done += count
                    this.length = maxOf(this.length, position + done)
                }
            }
        }
    }
    override suspend fun resize(size: Long) { checkBrowserPosition(size); access { it.truncate(size.toDouble()).await(); length = size } }
    override suspend fun flush() {
        access { active ->
            // FileSystemWritableFileStream commits on close. Reopen to keep this sink usable.
            active.close().await()
            writer = newWriter(handle)
        }
    }
    override suspend fun close() {
        withContext(NonCancellable) {
            lock.withLock {
                val active = writer ?: return@withLock
                writer = null
                try { active.close().await() }
                catch (error: Throwable) {
                    try { active.abort().await() } catch (closeError: Throwable) { if (error !== closeError) error.addSuppressed(closeError) }
                    throw error
                }
            }
        }
    }
    internal suspend fun abort() = withContext(NonCancellable) {
        lock.withLock {
            val active = writer ?: return@withLock
            writer = null
            active.abort().await()
        }
    }
}
private fun checkBrowserPosition(value: Long) { require(value in 0..9007199254740991L) { "Browser file offset exceeds exact integer range" } }
private fun checkedSize(value: Double): Long {
    require(value.isFinite() && value >= 0 && value <= 9007199254740991.0 && value == value.toLong().toDouble())
    return value.toLong()
}
private fun keepExisting(preserve: Boolean): JsAny = js("({keepExistingData: preserve})")
private fun abortLate(pending: Promise<BrowserFileWriter>): Unit = js("{ pending.then(writer => writer.abort()).catch(() => {}); }")
private suspend fun newWriter(handle: BrowserFileHandle, preserve: Boolean = true): BrowserFileWriter {
    val pending = handle.createWritable(keepExisting(preserve))
    return try { pending.await() } catch (error: CancellationException) { abortLate(pending); throw error }
}
