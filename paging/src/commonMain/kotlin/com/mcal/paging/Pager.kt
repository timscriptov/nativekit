package com.mcal.paging

import com.mcal.runtime.AsyncCloseable
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

public data class Page<K : Any, V : Any>(
    public val items: List<V>, public val previous: K? = null, public val next: K? = null,
)
public fun interface PageSource<K : Any, V : Any> {
    public suspend fun load(key: K, size: Int): Page<K, V>
}
public enum class PageDirection { Refresh, Prepend, Append }
public sealed interface PageLoadState {
    public data object Idle : PageLoadState
    public data object Loading : PageLoadState
    public data class Failed(public val error: Throwable) : PageLoadState
}
public data class PagingSnapshot<V : Any>(
    public val generation: Long = 0,
    public val items: List<V> = emptyList(),
    public val refresh: PageLoadState = PageLoadState.Idle,
    public val prepend: PageLoadState = PageLoadState.Idle,
    public val append: PageLoadState = PageLoadState.Idle,
    public val canPrepend: Boolean = false,
    public val canAppend: Boolean = false,
    public val closed: Boolean = false,
)

/**
 * Owns one bounded paging generation. Calls for the same direction share a request; source calls
 * are serialized and a refresh cancels and invalidates earlier work before requesting new data.
 * The caller-supplied key must remain stable for the lifetime of an item.
 */
public class Pager<K : Any, V : Any>(
    parent: CoroutineScope,
    private val source: PageSource<K, V>,
    private val initialKey: K,
    private val itemKey: (V) -> Any,
    private val pageSize: Int = 50,
    private val maximumPages: Int = 10,
    private val maximumItems: Int = 1000,
) : AsyncCloseable {
    init {
        require(parent.coroutineContext[Job] != null) { "Paging needs an owning job" }
        require(pageSize in 1..10_000 && maximumPages in 1..1024 && maximumItems in 1..1_000_000)
    }
    private data class Stored<K : Any, V : Any>(val request: K, val page: Page<K, V>)
    private data class Pending(val id: Long, val job: Deferred<Unit>)
    private val lock = Mutex()
    private val lane = Semaphore(1)
    private val owner = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + owner)
    private val pages = ArrayList<Stored<K, V>>()
    private val pending = mutableMapOf<PageDirection, Pending>()
    private val mutable = MutableStateFlow(PagingSnapshot<V>())
    public val state: StateFlow<PagingSnapshot<V>> = mutable.asStateFlow()
    private var generation = 0L
    private var nextId = 0L
    private var closed = false

    public suspend fun refresh(): Unit = request(PageDirection.Refresh)
    /** Cancels any current request and starts a distinct generation. */
    public suspend fun invalidate(): Unit = request(PageDirection.Refresh, force = true)
    public suspend fun append(): Unit = request(PageDirection.Append)
    public suspend fun prepend(): Unit = request(PageDirection.Prepend)
    public suspend fun retry(direction: PageDirection): Unit = request(direction)

    private suspend fun request(direction: PageDirection, force: Boolean = false) {
        val work = lock.withLock {
            check(!closed && owner.isActive) { "Pager is closed" }
            if (direction == PageDirection.Refresh) {
                if (!force) pending[direction]?.let { return@withLock it.job }
                check(generation < Long.MAX_VALUE); generation++
                pending.values.forEach { it.job.cancel() }; pending.clear(); pages.clear()
                mutable.value = PagingSnapshot(generation = generation)
            } else pending[direction]?.let { return@withLock it.job }
            val key = when (direction) {
                PageDirection.Refresh -> initialKey
                PageDirection.Prepend -> pages.firstOrNull()?.page?.previous
                PageDirection.Append -> pages.lastOrNull()?.page?.next
            } ?: return@withLock null
            check(nextId < Long.MAX_VALUE); val id = ++nextId; val current = generation
            val job = scope.async(start = CoroutineStart.LAZY) { load(direction, key, current, id) }
            pending[direction] = Pending(id, job); publish(direction, PageLoadState.Loading)
            job
        } ?: return
        work.start(); work.await()
    }
    private suspend fun load(direction: PageDirection, key: K, current: Long, id: Long) {
        try {
            val page = lane.withPermit {
                val loaded = lock.withLock { pages.any { it.request == key } }
                check(!loaded) { "Page source requested a key already present in this generation" }
                source.load(key, pageSize)
            }
            require(page.items.size <= maximumItems) { "Page exceeds the item limit" }
            require(page.previous != key && page.next != key) { "Page source returned its own key as a neighbour" }
            lock.withLock {
                if (closed || current != generation || pending[direction]?.id != id) return@withLock
                // Keep each page's complete snapshot so duplicate items remain available when
                // the page that first exposed them is evicted.
                val stored = Stored(key, page.copy(items = page.items.toList()))
                if (direction == PageDirection.Prepend) pages.add(0, stored) else pages.add(stored)
                while (pages.size > maximumPages || pages.sumOf { it.page.items.size.toLong() } > maximumItems) {
                    if (direction == PageDirection.Prepend) pages.removeAt(pages.lastIndex) else pages.removeAt(0)
                }
                pending.remove(direction); publish(direction, PageLoadState.Idle)
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { lock.withLock {
                if (!closed && current == generation && pending[direction]?.id == id) {
                    pending.remove(direction); publish(direction, PageLoadState.Idle)
                }
            } }
            throw cancelled
        } catch (error: Throwable) {
            lock.withLock {
                if (!closed && current == generation && pending[direction]?.id == id) {
                    pending.remove(direction); publish(direction, PageLoadState.Failed(error))
                }
            }
        }
    }
    private fun publish(direction: PageDirection, load: PageLoadState) {
        val old = mutable.value
        val known = mutableSetOf<Any>()
        mutable.value = old.copy(
            generation = generation,
            items = pages.flatMap { it.page.items }.filter { known.add(itemKey(it)) },
            refresh = if (direction == PageDirection.Refresh) load else old.refresh,
            prepend = if (direction == PageDirection.Prepend) load else old.prepend,
            append = if (direction == PageDirection.Append) load else old.append,
            canPrepend = pages.firstOrNull()?.page?.previous != null,
            canAppend = pages.lastOrNull()?.page?.next != null,
            closed = closed,
        )
    }
    override suspend fun closeAndJoin() {
        withContext(NonCancellable) {
            lock.withLock {
                if (!closed) {
                    closed = true; pending.values.forEach { it.job.cancel() }; pending.clear()
                    pages.clear(); mutable.value = PagingSnapshot(generation = generation, closed = true)
                    owner.cancel()
                }
            }
            owner.join()
        }
    }
}
