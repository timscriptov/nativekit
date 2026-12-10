package com.mcal.paging

import com.mcal.assets.AssetBytes
import com.mcal.assets.AssetLoader
import com.mcal.io.IoException
import kotlinx.coroutines.CancellationException

/** Supplies a stable key and versioned, bounded serialization for one page. */
public interface PageCodec<K : Any, V : Any> {
    public fun key(key: K, size: Int): String
    public fun encode(page: Page<K, V>): ByteArray
    public fun decode(bytes: ByteArray): Page<K, V>
}

/**
 * Writes successful pages to the asset cache, then uses them on eligible source failures.
 * The namespace distinguishes feeds and schema versions; the loader also isolates accounts.
 * This borrows the loader and never closes it. Cache errors are observable to the caller.
 */
public class CachedPageSource<K : Any, V : Any>(
    private val source: PageSource<K, V>,
    private val loader: AssetLoader,
    private val namespace: String,
    private val codec: PageCodec<K, V>,
    private val offlineFailure: (Throwable) -> Boolean = { it is IoException },
) : PageSource<K, V> {
    init { require(namespace.length in 1..1024) }
    override suspend fun load(key: K, size: Int): Page<K, V> {
        val pageKey = namespace.length.toString() + ":" + namespace + codec.key(key, size)
        val page = try { source.load(key, size) }
        catch (error: CancellationException) { throw error }
        catch (error: Throwable) {
            if (!offlineFailure(error)) throw error
            val cached = loader.readCached(pageKey) ?: throw error
            return codec.decode(cached.copy())
        }
        loader.putCached(pageKey, AssetBytes(codec.encode(page)))
        return page
    }
}
