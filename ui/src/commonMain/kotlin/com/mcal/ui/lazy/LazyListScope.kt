package com.mcal.ui.lazy

import com.mcal.ui.UiDsl
import com.mcal.ui.UiScope

/** Describes data and item factories. No widget is created until layout requests an item. */
@UiDsl
internal class LazyListScope internal constructor() {
    private data class PositionalKey(val index: Int)

    internal class Interval(
        val start: Int,
        val count: Int,
        val key: ((Int) -> Any)?,
        val contentType: (Int) -> Any?,
        val content: UiScope.(Int) -> Unit,
        val source: Any?,
    )

    internal val intervals = ArrayList<Interval>()
    internal var count = 0
        private set

    public fun item(key: Any? = null, contentType: Any? = null, content: UiScope.() -> Unit) {
        register(1, key?.let { value -> { _: Int -> value } }, { contentType }, key) { content() }
    }

    public fun items(
        count: Int,
        key: ((Int) -> Any)? = null,
        contentType: (Int) -> Any? = { null },
        itemContent: UiScope.(Int) -> Unit,
    ) {
        register(count, key, contentType, null, itemContent)
    }

    public fun <T> items(
        items: List<T>,
        key: ((T) -> Any)? = null,
        contentType: (T) -> Any? = { null },
        itemContent: UiScope.(T) -> Unit,
    ) {
        register(
            items.size,
            key?.let { k -> { index: Int -> k(items[index]) } },
            { contentType(items[it]) },
            items,
        ) {
            itemContent(items[it])
        }
    }

    public fun <T> itemsIndexed(
        items: List<T>,
        key: ((Int, T) -> Any)? = null,
        contentType: (Int, T) -> Any? = { _, _ -> null },
        itemContent: UiScope.(Int, T) -> Unit,
    ) {
        register(
            items.size,
            key?.let { k -> { index: Int -> k(index, items[index]) } },
            { contentType(it, items[it]) },
            items,
        ) {
            itemContent(it, items[it])
        }
    }

    public fun <T> items(
        items: Array<T>,
        key: ((T) -> Any)? = null,
        contentType: (T) -> Any? = { null },
        itemContent: UiScope.(T) -> Unit,
    ): Unit = items(items.asList(), key, contentType, itemContent)

    public fun <T> itemsIndexed(
        items: Array<T>,
        key: ((Int, T) -> Any)? = null,
        contentType: (Int, T) -> Any? = { _, _ -> null },
        itemContent: UiScope.(Int, T) -> Unit,
    ): Unit = itemsIndexed(items.asList(), key, contentType, itemContent)

    private fun register(
        size: Int,
        key: ((Int) -> Any)?,
        type: (Int) -> Any?,
        source: Any?,
        content: UiScope.(Int) -> Unit,
    ) {
        require(size >= 0 && size <= Int.MAX_VALUE - count) { "Invalid lazy item count" }
        if (size == 0) return
        intervals.add(Interval(count, size, key, type, content, source))
        count += size
    }

    internal fun interval(index: Int): Interval {
        require(index in 0 until count)
        var low = 0
        var high = intervals.lastIndex
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            if (intervals[mid].start <= index) low = mid else high = mid - 1
        }
        return intervals[low]
    }

    internal fun key(index: Int): Any =
        interval(index).let { it.key?.invoke(index - it.start) ?: PositionalKey(index) }
}
