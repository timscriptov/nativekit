package com.mcal.io

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Owns a copy of the input. Returned bytes never borrow caller or platform storage. */
public class ByteArraySource(bytes: ByteArray) : Source, RandomAccessSource {
    private val lock = Mutex()
    private var data = bytes.copyOf()
    private var cursor = 0
    private var closed = false
    override suspend fun size(): Long = lock.withLock { check(!closed); data.size.toLong() }
    override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int = lock.withLock {
        val count = readLocked(cursor.toLong(), destination, offset, length)
        if (count > 0) cursor += count
        count
    }
    override suspend fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int): Int = lock.withLock {
        readLocked(position, destination, offset, length)
    }
    private fun readLocked(position: Long, destination: ByteArray, offset: Int, length: Int): Int {
        check(!closed); checkRange(destination.size, offset, length); checkPosition(position, length)
        if (length == 0) return 0
        if (position >= data.size) return -1
        val count = minOf(length, data.size - position.toInt())
        data.copyInto(destination, offset, position.toInt(), position.toInt() + count)
        return count
    }
    override suspend fun close() { lock.withLock { closed = true; data = ByteArray(0) } }
}

/** Bounded in-memory output for small protocols, never an implicit whole-file archive buffer. */
public class ByteArraySink(public val maximumBytes: Int) : Sink, RandomAccessSink {
    private val lock = Mutex()
    private var data = ByteArray(0)
    private var used = 0
    private var cursor = 0
    private var closed = false
    init { require(maximumBytes >= 0) }
    override suspend fun size(): Long = lock.withLock { check(!closed); used.toLong() }
    public suspend fun snapshot(): ByteArray = lock.withLock { check(!closed); data.copyOf(used) }
    override suspend fun write(source: ByteArray, offset: Int, length: Int) {
        lock.withLock { writeLocked(cursor.toLong(), source, offset, length); cursor += length }
    }
    override suspend fun writeAt(position: Long, source: ByteArray, offset: Int, length: Int) {
        lock.withLock { writeLocked(position, source, offset, length) }
    }
    private fun reserve(end: Long) {
        if (end > maximumBytes) throw IoLimitException("Output exceeds $maximumBytes bytes")
        if (end > data.size) data = data.copyOf(maxOf(end, minOf(maximumBytes.toLong(), maxOf(16L, data.size * 2L))).toInt())
    }
    private fun writeLocked(position: Long, source: ByteArray, offset: Int, length: Int) {
        check(!closed); checkRange(source.size, offset, length); checkPosition(position, length)
        if (length == 0) return
        val end = position + length
        reserve(end)
        source.copyInto(data, position.toInt(), offset, offset + length)
        used = maxOf(used, end.toInt())
    }
    override suspend fun resize(size: Long) {
        lock.withLock {
            check(!closed); require(size >= 0); reserve(size)
            if (size < used) data.fill(0, size.toInt(), used)
            used = size.toInt()
        }
    }
    override suspend fun flush() { lock.withLock { check(!closed) } }
    override suspend fun close() { lock.withLock { closed = true; data = ByteArray(0); used = 0 } }
}

/**
 * An independent cursor, optionally bounded to [length] bytes. A short underlying file still
 * reports EOF; consumers needing exactly [length] bytes must check for premature EOF.
 * Closing the cursor closes its underlying reader by default.
 */
public fun RandomAccessSource.source(start: Long = 0, closeUnderlying: Boolean = true, length: Long? = null): Source {
    require(start >= 0 && (length == null || length >= 0 && length <= Long.MAX_VALUE - start))
    val owner = this
    return object : Source {
        private val lock = Mutex()
        private var position = start
        private var remaining = length
        private var closed = false
        override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int = lock.withLock {
            check(!closed)
            checkRange(destination.size, offset, length)
            if (length == 0) return@withLock 0
            if (remaining == 0L) return@withLock -1
            val requested = minOf(length.toLong(), remaining ?: length.toLong()).toInt()
            checkPosition(position, requested)
            val count = owner.readAt(position, destination, offset, requested)
            if (count != -1) checkReadCount(count, requested)
            if (count > 0) { position += count; remaining = remaining?.minus(count) }
            count
        }
        override suspend fun close() { lock.withLock { if (!closed) { closed = true; if (closeUnderlying) owner.close() } } }
    }
}

public fun RandomAccessSink.sink(start: Long = 0, closeUnderlying: Boolean = true): Sink {
    require(start >= 0)
    val owner = this
    return object : Sink {
        private val lock = Mutex()
        private var position = start
        private var closed = false
        override suspend fun write(source: ByteArray, offset: Int, length: Int) {
            lock.withLock { check(!closed); checkPosition(position, length); owner.writeAt(position, source, offset, length); position += length }
        }
        override suspend fun flush() { lock.withLock { check(!closed); owner.flush() } }
        override suspend fun close() { lock.withLock { if (!closed) { closed = true; if (closeUnderlying) owner.close() } } }
    }
}
