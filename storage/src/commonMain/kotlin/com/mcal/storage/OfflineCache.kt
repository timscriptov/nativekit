@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.storage

import com.mcal.io.*
import kotlinx.coroutines.*
import kotlinx.atomicfu.atomic
import kotlin.random.Random
import kotlin.time.Clock

public data class CacheLimits(public val entries: Int = 1024, public val blobBytes: Int = 8*1024*1024, public val totalBytes: Long = 64L*1024*1024) {
    init { require(entries in 1..10_000 && blobBytes in 1..64*1024*1024 && totalBytes in 1..4L*1024*1024*1024) }
}
public data class CacheMetadata(public val expiresAtMillis: Long? = null, public val contentType: String? = null, public val etag: String? = null) {
    init { require((contentType?.length ?: 0)<=256 && (etag?.length ?: 0)<=4096);require(expiresAtMillis==null || expiresAtMillis>=0); require((contentType?.encodeToByteArray(throwOnInvalidSequence=true)?.size ?: 0)<=256 && (etag?.encodeToByteArray(throwOnInvalidSequence=true)?.size ?: 0)<=4096) }
}
public data class CachedBytes(public val bytes: ByteArray, public val metadata: CacheMetadata, public val stale: Boolean)

/** Persistent bounded LRU blob cache. Metadata commits only after a complete immutable blob exists.
 * Cancelled commits may leave unreferenced blobs; prune/open recovers those under the same namespace
 * lease. No network request or freshness policy is hidden in this service. Origin eviction applies.
 */
public class OfflineCache private constructor(private val files: FileSystem,private val directory: String,private val database: KeyValueDatabase,private val limits: CacheLimits) : IoResource {
    private val job=SupervisorJob();private val scope=CoroutineScope(job);private val closed=atomic(false);private val pending=atomic(0)
    private suspend fun <T> operation(block: suspend ()->T):T {
        checkNoExclusiveLease();check(!closed.value){"Cache is closed"}
        if(pending.incrementAndGet()>8){pending.decrementAndGet();throw IoLimitException("Too many pending cache operations")}
        val task=scope.async(currentCoroutineContext().minusKey(Job),start=CoroutineStart.ATOMIC){currentCoroutineContext().ensureActive();block()}
        try{return task.await()}finally{withContext(NonCancellable){task.cancelAndJoin()};pending.decrementAndGet()}
    }
    public suspend fun get(key: String, allowStale: Boolean = false, nowMillis: Long = Clock.System.now().toEpochMilliseconds()): CachedBytes? = operation { validateKey(key);database.transaction {
        val value=get("item/$key") ?: return@transaction null
        val entry=CacheRecord.decode(value)
        val stale=entry.metadata.expiresAtMillis?.let{it<=nowMillis} ?: false
        if(stale&&!allowStale)return@transaction null
        val path="$directory/${entry.blob}";val info=files.info(path)
        if(info?.kind!=FileKind.File || info.size!=entry.size) { remove("item/$key"); return@transaction null }
        val bytes=files.openRead(path).use { it.source(closeUnderlying=false).use { input -> input.readByteArray(limits.blobBytes) } }
        put("item/$key",entry.copy(access=nowMillis).encode())
        CachedBytes(bytes,entry.metadata,stale)
    } }
    /** Borrows input for this call. Materialization is explicitly bounded by blobBytes. */
    public suspend fun put(key: String, input: Source, metadata: CacheMetadata = CacheMetadata(), nowMillis: Long = Clock.System.now().toEpochMilliseconds()) {
        validateKey(key)
        operation { storeBytes(key,input.readByteArray(limits.blobBytes),metadata,nowMillis) }
    }
    public suspend fun put(key: String, bytes: ByteArray, metadata: CacheMetadata = CacheMetadata(), nowMillis: Long = Clock.System.now().toEpochMilliseconds()) {
        operation { storeBytes(key,bytes,metadata,nowMillis) }
    }
    private fun validateKey(key: String) { require(key.length in 1..240 && key.encodeToByteArray(throwOnInvalidSequence=true).size<=240 && '\u0000' !in key) }
    private suspend fun storeBytes(key: String, bytes: ByteArray, metadata: CacheMetadata, nowMillis: Long) {
        validateKey(key)
        if(bytes.size>limits.blobBytes || bytes.size>limits.totalBytes)throw IoLimitException("Cache blob exceeds limits")
        val owned=bytes.copyOf()
        database.transaction {
            recoverBlobs(this,null)
            val entries=keys("item/").associateWith { CacheRecord.decode(checkNotNull(get(it))) }.toMutableMap()
            entries.remove("item/$key")
            var total=entries.values.sumOf{it.size}
            // Map.Entry views are invalidated by removal on Wasm; snapshot values
            // before evicting so every victim remains independent of the live map.
            val order=entries.map { it.key to it.value }.sortedWith(compareBy({it.second.access},{it.first})).iterator()
            while(entries.size>=limits.entries || total>limits.totalBytes-owned.size){
                val (victim,record)=order.next();entries.remove(victim);total-=record.size;remove(victim)
            }
            var name=""
            repeat(32){ if(name.isEmpty()) { val candidate="blob-${Random.nextLong().toULong().toString(16)}-${Random.nextLong().toULong().toString(16)}"; if(files.info("$directory/$candidate")==null)name=candidate } }
            if(name.isEmpty())throw StorageException("Unable to reserve cache blob")
            files.atomicWrite("$directory/$name",owned)
            put("item/$key",CacheRecord(name,owned.size.toLong(),nowMillis,metadata).encode())
        }
        database.transaction { recoverBlobs(this,null) }
    }
    public suspend fun remove(key: String): Boolean = operation { validateKey(key);val removed=database.remove("item/$key");database.transaction { recoverBlobs(this,null) };removed }
    public suspend fun prune(expiredBeforeMillis: Long? = null) {
        require(expiredBeforeMillis==null || expiredBeforeMillis>=0)
        operation { database.transaction { recoverBlobs(this,expiredBeforeMillis) } }
    }
    private suspend fun recoverBlobs(transaction: DatabaseTransaction,expiredBeforeMillis: Long?) {
        val keep=mutableSetOf<String>()
        transaction.keys("item/").forEach { key ->
            val entry=CacheRecord.decode(checkNotNull(transaction.get(key)))
            if(expiredBeforeMillis!=null && entry.metadata.expiresAtMillis?.let{it<=expiredBeforeMillis}==true)transaction.remove(key)else keep.add(entry.blob)
        }
        // Cache references whose expiration was explicitly purged may become a cache miss if
        // cancellation rolls metadata back. Live committed blobs are never deleted here.
        files.openDirectory(directory).use { reader ->
            var count=0
            while(true){val entry=reader.next() ?: break
                if(++count>limits.entries*4+128)throw IoLimitException("Cache directory exceeds recovery limit")
                if(entry.kind==FileKind.File && entry.name.matches(Regex("blob-[a-f0-9]+-[a-f0-9]+(?:\\.nativekit-[A-Za-z0-9]{6,16})?")) && entry.name !in keep)files.delete("$directory/${entry.name}")
            }
        }
    }
    override suspend fun close() { withContext(NonCancellable){closed.value=true;job.cancelAndJoin();database.close()} }
    public companion object {
        public suspend fun open(applicationId: String, name: String = "default", limits: CacheLimits = CacheLimits()): OfflineCache {
            require(name.length in 1..80 && name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]*")))
            val files=FileSystem.applicationData(applicationId);val directory="cache/$name";files.createDirectories(directory)
            val database=KeyValueDatabase.open(files,"cache_$name",StorageLimits(keys=limits.entries+8,keyBytes=256,valueBytes=8192,snapshotBytes=minOf(64L*1024*1024,(limits.entries+8L)*8704+24).toInt()))
            val cache=OfflineCache(files,directory,database,limits)
            try{cache.prune();return cache}catch(error: Throwable){withContext(NonCancellable){cache.close()};throw error}
        }
    }
}
internal data class CacheRecord(val blob: String,val size: Long,val access: Long,val metadata: CacheMetadata) {
    fun encode(): ByteArray {
        val strings=listOf(blob,metadata.contentType ?: "",metadata.etag ?: "")
        return encodeLong(size)+encodeLong(access)+encodeLong(metadata.expiresAtMillis ?: -1)+strings.flatMap { value ->
            val bytes=value.encodeToByteArray(throwOnInvalidSequence=true);(encodeLong(bytes.size.toLong())+bytes).asIterable()
        }.toByteArray()
    }
    companion object {
        fun decode(bytes: ByteArray): CacheRecord {
            var offset=0
            fun long(): Long {if(offset>bytes.size-8)throw StorageCorruptionException("Invalid cache record");return decodeLong(bytes.copyOfRange(offset,offset+8)).also{offset+=8}}
            fun string(max: Int): String {val count=long();if(count !in 0..max.toLong() || count>bytes.size-offset)throw StorageCorruptionException("Invalid cache record");return try{bytes.decodeToString(offset,offset+count.toInt(),throwOnInvalidSequence=true).also{offset+=count.toInt()}}catch(error: CharacterCodingException){throw StorageCorruptionException("Invalid cache record")}}
            val size=long();val access=long();val expires=long();val blob=string(80);val type=string(256);val etag=string(4096)
            if(size !in 0..64L*1024*1024 || expires< -1 || offset!=bytes.size || !blob.matches(Regex("blob-[a-f0-9]+-[a-f0-9]+")))throw StorageCorruptionException("Invalid cache record")
            return CacheRecord(blob,size,access,CacheMetadata(expires.takeIf{it>=0},type.takeIf{it.isNotEmpty()},etag.takeIf{it.isNotEmpty()}))
        }
    }
}
