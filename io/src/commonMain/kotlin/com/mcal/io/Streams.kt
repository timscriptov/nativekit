package com.mcal.io

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import com.mcal.runtime.AsyncCloseable

public open class IoException(message: String, cause: Throwable? = null) : Exception(message, cause)
public class EndOfSourceException(message: String = "Unexpected end of source") : IoException(message)
public class IoLimitException(message: String) : IoException(message)
public enum class FileWriteMode { CreateOrTruncate, OpenExisting }

/** Close may commit buffered data. Callers must await it, including during cancellation. */
public interface IoResource : AsyncCloseable {
    public suspend fun close()
    override suspend fun closeAndJoin() { close() }
}

/** A nonempty read returns 1..length, or -1 at EOF. Zero is reserved for an empty request. */
public interface Source : IoResource {
    public suspend fun read(destination: ByteArray, offset: Int = 0, length: Int = destination.size - offset): Int
}

/** Writes the entire range or throws. A failing or cancelled write can have written a prefix. */
public interface Sink : IoResource {
    public suspend fun write(source: ByteArray, offset: Int = 0, length: Int = source.size - offset)
    public suspend fun flush()
}

/** Independent offsets allow archive directory reads without changing another stream's cursor. */
public interface RandomAccessSource : IoResource {
    public suspend fun size(): Long
    public suspend fun readAt(position: Long, destination: ByteArray, offset: Int = 0, length: Int = destination.size - offset): Int
}

public interface RandomAccessSink : IoResource {
    public suspend fun size(): Long
    public suspend fun writeAt(position: Long, source: ByteArray, offset: Int = 0, length: Int = source.size - offset)
    public suspend fun resize(size: Long)
    public suspend fun flush()
}

/** Preserves the operation failure if closing also fails. */
public suspend inline fun <T : IoResource, R> T.use(block: (T) -> R): R {
    var failure: Throwable? = null
    try { return block(this) }
    catch (error: Throwable) { failure = error; throw error }
    finally {
        withContext(NonCancellable) {
            try { close() } catch (error: Throwable) {
                val original = failure
                if (original == null) throw error else if (original !== error) original.addSuppressed(error)
            }
        }
    }
}

public suspend fun Source.readFully(destination: ByteArray, offset: Int = 0, length: Int = destination.size - offset) {
    checkRange(destination.size, offset, length)
    var done = 0
    while (done < length) {
        currentCoroutineContext().ensureActive()
        val count = read(destination, offset + done, length - done)
        if (count == -1) throw EndOfSourceException()
        checkReadCount(count, length - done)
        done += count
    }
}

/** Streaming copy with one reusable buffer; maximumBytes also covers a hostile/unbounded source. */
public suspend fun Source.copyTo(sink: Sink, maximumBytes: Long = Long.MAX_VALUE, bufferSize: Int = 64 * 1024,
    progress: (Long) -> Unit = {}): Long {
    require(maximumBytes >= 0 && bufferSize in 1..1024 * 1024)
    val buffer = ByteArray(bufferSize)
    var total = 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        val remaining = maximumBytes - total
        val requested = if (remaining < buffer.size) (remaining + 1).toInt() else buffer.size
        val count = read(buffer, 0, requested)
        if (count == -1) return total
        checkReadCount(count, requested)
        if (count > remaining) throw IoLimitException("Source exceeds $maximumBytes bytes")
        sink.write(buffer, 0, count)
        total += count
        progress(total)
    }
}

/** Explicitly bounded materialization. Use copyTo for media/files instead. */
public suspend fun Source.readByteArray(maximumBytes: Int): ByteArray = ByteArraySink(maximumBytes).use { output ->
    copyTo(output, maximumBytes.toLong())
    output.snapshot()
}

internal fun checkRange(size: Int, offset: Int, length: Int) {
    require(offset >= 0 && length >= 0 && offset <= size && length <= size - offset) { "Invalid byte range" }
}
internal fun checkPosition(position: Long, length: Int) {
    require(length >= 0 && position >= 0 && position <= Long.MAX_VALUE - length) { "Invalid file offset" }
}
internal fun checkReadCount(count: Int, requested: Int) {
    if (count !in 1..requested) throw IoException("Source returned $count for a $requested-byte read")
}
