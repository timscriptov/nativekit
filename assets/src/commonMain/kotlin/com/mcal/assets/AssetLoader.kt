package com.mcal.assets

import com.mcal.io.*
import com.mcal.net.*
import com.mcal.runtime.AsyncCloseable
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.kotlincrypto.hash.sha2.SHA256

/** An immutable snapshot; every access returns an independent copy. */
public class AssetBytes(bytes: ByteArray) {
    private val data = bytes.copyOf()
    public val size: Int get() = data.size
    public fun copy(): ByteArray = data.copyOf()
}
public sealed interface AssetSource {
    /** revision must change when a cached file changes. Null disables caching. */
    public data class File(public val path: String, public val revision: String? = null) : AssetSource
    /** partition must change with credentials, including ambient browser cookies. Null disables caching and sharing. */
    public data class Network(public val url: String, public val headers: HttpHeaders = HttpHeaders(), public val partition: String? = null) : AssetSource
    public class Bytes(bytes: ByteArray) : AssetSource { internal val value = bytes.copyOf() }
}
public enum class AssetPolicy { Bypass, CacheFirst, OfflineOnly, Refresh }
public class AssetUnavailableException(message: String) : Exception(message)
public data class AssetLimits(
    public val maximumAssetBytes: Int = 16 * 1024 * 1024,
    public val memoryCacheBytes: Long = 64L * 1024 * 1024,
    public val diskCacheBytes: Long = 256L * 1024 * 1024,
    public val concurrentLoads: Int = 4,
    public val pendingLoads: Int = 64,
) {
    init {
        require(maximumAssetBytes in 1..256 * 1024 * 1024)
        require(memoryCacheBytes in 0..(2L * 1024 * 1024 * 1024) && diskCacheBytes in 0..(16L * 1024 * 1024 * 1024))
        require(concurrentLoads in 1..64 && pendingLoads in concurrentLoads..1024)
    }
}

/**
 * Owns its HTTP client and pending work. Namespace identifies both app and account; change it
 * on logout. Cached HTTP requests additionally require a credential partition. Cache budgets
 * exclude caller snapshots and bounded active load buffers.
 */
public class AssetLoader private constructor(
    parent: CoroutineScope, private val files: FileSystem, private val client: HttpClient,
    namespace: String, private val limits: AssetLimits,
) : AsyncCloseable {
    init { require(parent.coroutineContext[Job] != null); require(namespace.length in 1..1024) }
    private class Pending(val job: Deferred<AssetBytes>, var waiters: Int)
    private val owner = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + owner)
    private val lock = Mutex()
    private val lane = Semaphore(limits.concurrentLoads)
    private val disk = AssetDiskCache(files, namespace, limits)
    private val pending = mutableMapOf<String, Pending>()
    private val memory = linkedMapOf<String, AssetBytes>()
    private var memorySize = 0L
    private var serial = 0L
    private var cacheOperations = 0
    private var closed = false
    private var closing: CompletableDeferred<Unit>? = null

    public suspend fun load(source: AssetSource, policy: AssetPolicy = AssetPolicy.Bypass): AssetBytes {
        val identity = identity(source)
        if (policy == AssetPolicy.OfflineOnly && identity == null) throw AssetUnavailableException("Source has no cache identity")
        val pair = lock.withLock {
            check(!closed && owner.isActive) { "Asset loader is closed" }
            val key = if (identity == null || policy == AssetPolicy.Bypass) {
                check(serial < Long.MAX_VALUE); "private:" + ++serial
            } else policy.name + ":" + identity
            val existing = pending[key]
            if (existing != null) { existing.waiters++; key to existing }
            else {
                check(pending.size + cacheOperations < limits.pendingLoads) { "Asset load queue is full" }
                val task = scope.async(start = CoroutineStart.LAZY) { lane.withPermit { fetch(source, policy, identity) } }
                val entry = Pending(task, 1); pending[key] = entry; key to entry
            }
        }
        try { pair.second.job.start(); return AssetBytes(pair.second.job.await().copy()) }
        finally { withContext(NonCancellable) {
            val join = lock.withLock {
                val (key, entry) = pair
                entry.waiters--
                if (entry.waiters == 0 && pending[key] === entry) {
                    pending.remove(key)
                    if (!entry.job.isCompleted) { entry.job.cancel(); entry.job } else null
                } else null
            }
            join?.join()
        } }
    }
    private suspend fun fetch(source: AssetSource, policy: AssetPolicy, key: String?): AssetBytes {
        if (key != null && (policy == AssetPolicy.CacheFirst || policy == AssetPolicy.OfflineOnly)) {
            val cached = lock.withLock { memory.remove(key)?.also { memory[key] = it } }
                ?: disk.read(key)?.also { remember(key, it) }
            if (cached != null) return cached
            if (policy == AssetPolicy.OfflineOnly) throw AssetUnavailableException("Asset is not cached")
        }
        var cacheable = key != null && policy != AssetPolicy.Bypass
        val bytes = when (source) {
            is AssetSource.Bytes -> { require(source.value.size <= limits.maximumAssetBytes); source.value.copyOf() }
            is AssetSource.File -> files.openRead(source.path).source().use { it.readByteArray(limits.maximumAssetBytes) }
            is AssetSource.Network -> client.execute(HttpRequest(source.url, headers = source.headers)).use { response ->
                if (response.status !in 200..299) throw NetworkException(NetworkFailure.Transport, "HTTP " + response.status, httpStatus = response.status)
                val directives = response.headers.getAll("cache-control").joinToString(",").lowercase().split(",").map { it.trim().substringBefore("=") }
                if ("no-store" in directives || response.headers.getAll("vary").any { value -> value.split(",").any { it.trim() == "*" } }) cacheable = false
                response.body.readByteArray(limits.maximumAssetBytes)
            }
        }
        val result = AssetBytes(bytes)
        if (key != null && policy != AssetPolicy.Bypass) {
            if (cacheable) { disk.write(key, result); remember(key, result) }
            else { lock.withLock { memory.remove(key)?.let { memorySize -= it.size } }; disk.remove(key) }
        }
        return result
    }
    private suspend fun remember(key: String, value: AssetBytes) = lock.withLock {
        memory.remove(key)?.let { memorySize -= it.size }
        if (value.size.toLong() <= limits.memoryCacheBytes) {
            while (memorySize + value.size > limits.memoryCacheBytes) {
                val first = memory.entries.first(); memory.remove(first.key); memorySize -= first.value.size
            }
            memory[key] = value; memorySize += value.size
        }
    }
    /** Stores an application-owned encoded value in this account namespace. */
    public suspend fun putCached(key: String, bytes: AssetBytes) = owned {
        require(key.length in 1..65536 && bytes.size <= limits.maximumAssetBytes)
        val cacheKey = hash(("application:" + key).encodeToByteArray())
        disk.write(cacheKey, bytes)
        remember(cacheKey, bytes)
    }
    /** Returns an independent snapshot or null when the entry is absent. */
    public suspend fun readCached(key: String): AssetBytes? = owned {
        require(key.length in 1..65536)
        val cacheKey = hash(("application:" + key).encodeToByteArray())
        val cached = lock.withLock {
            check(!closed && owner.isActive) { "Asset loader is closed" }
            memory.remove(cacheKey)?.also { memory[cacheKey] = it }
        } ?: disk.read(cacheKey)?.also { remember(cacheKey, it) }
        cached?.let { AssetBytes(it.copy()) }
    }
    public suspend fun clearCache() = owned { lock.withLock { memory.clear(); memorySize = 0 }; disk.clear() }
    private suspend fun <T> owned(block: suspend () -> T): T {
        val task = lock.withLock {
            check(!closed && owner.isActive) { "Asset loader is closed" }
            check(pending.size + cacheOperations < limits.pendingLoads) { "Asset load queue is full" }
            cacheOperations++
            scope.async(start = CoroutineStart.LAZY) { block() }
        }
        try { task.start(); return task.await() }
        finally { withContext(NonCancellable) {
            if (!task.isCompleted) task.cancelAndJoin()
            lock.withLock { cacheOperations-- }
        } }
    }
    override suspend fun closeAndJoin() = withContext(NonCancellable) {
        val (completion, initiator) = lock.withLock {
            closing?.let { return@withLock it to false }
            val done = CompletableDeferred<Unit>(); closing = done; closed = true; owner.cancel(); done to true
        }
        if (initiator) {
            try { owner.join(); client.closeAndJoin(); completion.complete(Unit) }
            catch (e: Throwable) { completion.completeExceptionally(e) }
        }
        completion.await()
    }
    public companion object {
        public suspend fun open(parent: CoroutineScope, applicationId: String, namespace: String, limits: AssetLimits = AssetLimits()): AssetLoader {
            require(namespace.length in 1..1024)
            val files = FileSystem.applicationData(applicationId)
            val client = HttpClient.open()
            return AssetLoader(parent, files, client, namespace, limits)
        }
    }
}

internal fun hash(value: ByteArray): String = SHA256().digest(value).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
internal fun identity(source: AssetSource): String? {
    val parts = when (source) {
        is AssetSource.Bytes -> return null
        is AssetSource.File -> listOf("file", source.path, source.revision ?: return null)
        is AssetSource.Network -> listOf("http", source.url, source.partition ?: return null) +
            source.headers.entries.flatMap { listOf(it.first.lowercase(), it.second) }
    }
    require(parts.all { it.length <= 64 * 1024 })
    return hash(parts.joinToString("") { it.length.toString() + ":" + it }.encodeToByteArray())
}
