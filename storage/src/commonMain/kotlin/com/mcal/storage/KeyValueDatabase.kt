@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.storage

import com.mcal.io.*
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

public open class StorageException(message: String, cause: Throwable? = null) : IoException(message,cause)
public class StorageCorruptionException(message: String) : StorageException(message)
public class StorageTypeException(message: String) : StorageException(message)
public class StorageReentryException : StorageException("Nested or cross-namespace database transactions are forbidden")
public data class StorageLimits(public val keys: Int = 10_000, public val keyBytes: Int = 256,
    public val valueBytes: Int = 1024*1024, public val snapshotBytes: Int = 16*1024*1024) {
    init { require(keys in 1..100_000 && keyBytes in 1..4096 && valueBytes in 1..32*1024*1024 && snapshotBytes in 24..64*1024*1024) }
}
private class TransactionContext : AbstractCoroutineContextElement(Key) { companion object Key : CoroutineContext.Key<TransactionContext> }

/** A bounded serializable key/value database, not an SQL engine. Every transaction reloads the
 * latest checksummed snapshot while holding an OS/origin-wide lease. Writes publish once after the
 * block succeeds. A cancelled/failed block never commits. Cancellation/failure during publication
 * can have committed; reopen/read to resolve its outcome. Close cancels and joins in-flight work.
 */
public class KeyValueDatabase private constructor(private val files: FileSystem, private val directory: String, private val limits: StorageLimits) : IoResource {
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job)
    private val lock = Mutex()
    private val closed = atomic(false)
    private val pending = atomic(0)
    public suspend fun <T> transaction(block: suspend DatabaseTransaction.() -> T): T {
        if (currentCoroutineContext()[TransactionContext] != null) throw StorageReentryException()
        checkNoExclusiveLease()
        check(!closed.value) { "Database is closed" }
        if (pending.incrementAndGet() > 64) { pending.decrementAndGet(); throw IoLimitException("Too many pending database transactions") }
        val task = scope.async(currentCoroutineContext().minusKey(Job), start=CoroutineStart.ATOMIC) {
            currentCoroutineContext().ensureActive()
            lock.withLock {
                check(!closed.value) { "Database is closed" }
                files.withExclusiveLease("$directory/namespace.lock") {
                    withContext(TransactionContext()) {
                        recoverTemporaryFiles()
                        val snapshot = readSnapshot()
                        val transaction = DatabaseTransaction(snapshot.records, limits)
                        try {
                            val value = transaction.block()
                            currentCoroutineContext().ensureActive()
                            val records = transaction.finish()
                            if (records != null) {
                                if (snapshot.revision == Long.MAX_VALUE) throw IoLimitException("Database revision exhausted")
                                files.atomicWrite("$directory/snapshot-${(snapshot.revision+1)%2}.nkdb", SnapshotCodec.encode(Snapshot(snapshot.revision+1,records),limits))
                            }
                            value
                        } finally { transaction.invalidate() }
                    }
                }
            }
        }
        try { return task.await() } finally { withContext(NonCancellable) { task.cancelAndJoin() }; pending.decrementAndGet() }
    }
    public suspend fun get(key: String): ByteArray? = transaction { get(key) }
    public suspend fun put(key: String, value: ByteArray) { transaction { put(key,value) } }
    public suspend fun remove(key: String): Boolean = transaction { remove(key) }
    private suspend fun recoverTemporaryFiles() {
        files.openDirectory(directory).use { cursor ->
            var count=0
            while(true) { val entry=cursor.next() ?: break
                if(++count>128)throw IoLimitException("Database directory exceeds recovery limit")
                // No SDK writer for this namespace can still be active while its lease is held.
                if(entry.kind==FileKind.File && entry.name.matches(Regex("snapshot-[01]\\.nkdb\\.nativekit-[A-Za-z0-9]{6,16}")))files.delete("$directory/${entry.name}")
            }
        }
    }
    private suspend fun readSnapshot(): Snapshot {
        var latest: Snapshot?=null; var invalid=false
        // Two validated generations preserve the last committed snapshot when a new OPFS file
        // was created but the browser/tab died before its transactional writer committed.
        repeat(2) { slot ->
            val path="$directory/snapshot-$slot.nkdb"; val info=files.info(path) ?: return@repeat
            val size=info.size
            if(info.kind!=FileKind.File || size==null) { invalid=true; return@repeat }
            if(size>limits.snapshotBytes)throw IoLimitException("Snapshot exceeds configured limit")
            if(size==0L)return@repeat // Never a valid commit; initial OPFS handle placeholder.
            val decoded=try { files.openRead(path).use { it.source(closeUnderlying=false).use { input -> SnapshotCodec.decode(input.readByteArray(limits.snapshotBytes),limits) } } }
                catch(error: StorageCorruptionException){invalid=true;return@repeat}
            if(decoded.revision%2!=slot.toLong()) { invalid=true; return@repeat }
            if(latest==null || decoded.revision>checkNotNull(latest).revision)latest=decoded
        }
        return latest ?: if(invalid)throw StorageCorruptionException("No valid database snapshot generation") else Snapshot(0,linkedMapOf())
    }
    override suspend fun close() {
        if(currentCoroutineContext()[TransactionContext]!=null)throw StorageReentryException()
        withContext(NonCancellable) { closed.value=true; job.cancelAndJoin() }
    }
    public companion object {
        public suspend fun open(applicationId: String, name: String = "default", limits: StorageLimits = StorageLimits()): KeyValueDatabase = open(FileSystem.applicationData(applicationId),name,limits)
        /** Borrows storage; opened file handles and leases are scoped to each transaction. */
        public suspend fun open(files: FileSystem, name: String, limits: StorageLimits = StorageLimits()): KeyValueDatabase {
            require(name.length in 1..96 && name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]*")))
            val directory = "databases/$name"; files.createDirectories(directory)
            val database = KeyValueDatabase(files,directory,limits)
            try { database.transaction { }; return database }
            catch(error: Throwable) { withContext(NonCancellable) { database.close() }; throw error }
        }
    }
}

/** Values are owned copies. A transaction becomes unusable as soon as its block returns; it must
 * not escape to detached work. Child operations serialize access and observe the same private view.
 */
public class DatabaseTransaction internal constructor(records: LinkedHashMap<String,ByteArray>,private val limits: StorageLimits) {
    private val lock = SynchronizedObject()
    private var records: LinkedHashMap<String,ByteArray>? = records
    private var dirty = false
    private var bytes = records.entries.sumOf { 8L + it.key.encodeToByteArray().size + it.value.size } + 24
    internal val maximumValueBytes: Int get() = limits.valueBytes
    private fun active(): LinkedHashMap<String,ByteArray> = checkNotNull(records) { "Transaction has ended" }
    private fun key(value: String): Int {
        require(value.length in 1..limits.keyBytes) { "Invalid storage key" }
        val size = value.encodeToByteArray(throwOnInvalidSequence=true).size
        require(size in 1..limits.keyBytes && '\u0000' !in value) { "Invalid storage key" }; return size
    }
    public fun get(key: String): ByteArray? = synchronized(lock) { key(key); active()[key]?.copyOf() }
    public fun contains(key: String): Boolean = synchronized(lock) { key(key); active().containsKey(key) }
    public fun keys(prefix: String = "", maximum: Int = limits.keys): List<String> = synchronized(lock) {
        require(maximum in 0..limits.keys); val values = active().keys.filter { it.startsWith(prefix) }
        if(values.size > maximum) throw IoLimitException("Key query exceeds $maximum entries"); values
    }
    public fun put(key: String, value: ByteArray) { synchronized(lock) {
        val keyBytes=key(key); require(value.size <= limits.valueBytes) { "Value exceeds storage limit" }
        val values=active(); val old=values[key]; val next=bytes-(old?.size ?: 0)+value.size+(if(old==null)8+keyBytes else 0)
        if(next>limits.snapshotBytes || old==null && values.size==limits.keys) throw IoLimitException("Transaction exceeds database limits")
        values[key]=value.copyOf(); bytes=next; dirty=true
    } }
    public fun remove(key: String): Boolean = synchronized(lock) {
        val keyBytes=key(key); val old=active().remove(key) ?: return@synchronized false
        bytes-=8+keyBytes+old.size; dirty=true; true
    }
    internal fun finish(): LinkedHashMap<String,ByteArray>? = synchronized(lock) { val values=active(); records=null; if(dirty)values else null }
    internal fun invalidate() { synchronized(lock) { records=null } }
}
