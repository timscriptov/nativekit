package com.mcal.ui.lazy

import com.mcal.ui.widget.UiNode

internal class UiLazyRuntime(
    val key: String,
    var provider: LazyListScope,
    var state: LazyListState,
    val compose: (LazyListScope, Int, String) -> UiNode.Group,
    private val forget: (String) -> Unit,
    private val deactivate: (String) -> Unit = {},
) {
    private data class Identity(var index: Int, val token: String)

    private val identities = HashMap<Any, Identity>()
    private val cache = HashMap<Int, UiNode.Group>()
    private var serial = 0
    private var width = -1f
    private var horizontal = false
    private var gap = -1f
    private var sizes = UiLazySizeIndex(provider.count, if(state.snapExtent>0)state.snapExtent.toDouble()else 64.0, 0.0)
    var pager: com.mcal.ui.pager.PagerState? = null
    var pageSize: com.mcal.ui.pager.PageSize = com.mcal.ui.pager.PageSize.Fill
    var userScrollEnabled: Boolean = true
    private var estimatedSize = -1f
    var pinnedIndex: Int? = null
    val prefix = "@lazy/$key/"

    init {
        state.restoredAnchorToken?.let { token ->
            val index = (0 until provider.count).firstOrNull {
                com.mcal.ui.runtime.stableUiKeyToken(listOf(provider.key(it))) == token
            }
            if (index != null) state.pending = index to state.anchorOffset
            state.restoredAnchorToken = null
        }
        if(state.pending==null){
            val saved=state.firstVisibleItemKey?.let{findKey(provider,it)}
            state.pending=(saved ?: state.firstVisibleItemIndex) to state.anchorOffset
        }
    }

    /** Input can arrive before data recomposes the list and before its next layout pass. */
    fun scrollAnchor(offset: Float) {
        if (provider.count == 0) return
        val index = sizes.indexAt(offset.toDouble())
        state.firstVisibleItemIndex = index
        state.firstVisibleItemScrollOffset = (offset - sizes.offset(index)).toFloat()
        state.firstVisibleItemKey=provider.key(index)
        state.anchorOffset=state.firstVisibleItemScrollOffset
        state.positionChanged?.invoke(index, state.firstVisibleItemScrollOffset)
    }

    fun update(next: LazyListScope, nextState: LazyListState) {
        val anchor =
            state.firstVisibleItemKey ?: if (provider.count > 0)
                provider.key(state.firstVisibleItemIndex.coerceAtMost(provider.count - 1))
            else null
        val pinnedKey = pinnedIndex?.takeIf { it in 0 until provider.count }?.let(provider::key)
        val missing =
            identities
                .filter { (id, old) -> old.index >= next.count || next.key(old.index) != id }
                .keys
                .toMutableSet()
        if (missing.isNotEmpty()) {
            for (index in 0 until next.count) {
                val id = next.key(index)
                if (missing.remove(id)) identities[id]?.index = index
                if (missing.isEmpty()) break
            }
            for (id in missing) identities.remove(id)?.let { forget("$prefix${it.token}/") }
        }
        if (nextState === state && nextState.pending == null && anchor != null) {
            val index = identities[anchor]?.index ?: findKey(next, anchor)
            if (index != null) nextState.pending = index to state.anchorOffset
        }
        provider = next
        state = nextState
        cache.values.toList().forEach { deactivate(it.key) }
        cache.clear()
        width = -1f
        pinnedIndex = pinnedKey?.let { identities[it]?.index ?: findKey(next, it) }
    }

    fun sizes(width: Float, gap: Float, horizontal: Boolean): UiLazySizeIndex {
        if (
            this.width != width ||
                this.gap != gap ||
                this.horizontal != horizontal ||
                sizes.count != provider.count || estimatedSize != state.snapExtent
        ) {
            estimatedSize = state.snapExtent
            this.width = width
            this.horizontal = horizontal
            this.gap = gap
            sizes = UiLazySizeIndex(provider.count, if(state.snapExtent>0)(state.snapExtent - if(pager!=null)gap else 0f).coerceAtLeast(1f).toDouble()else 64.0, gap.toDouble())
        }
        return sizes
    }

    fun item(index: Int): UiNode.Group =
        cache.getOrPut(index) {
            val id = provider.key(index)
            val identity = identities.getOrPut(id) { Identity(index, com.mcal.ui.runtime.stableUiKeyToken(listOf(id)) ?: (serial++).toString()) }
            require(identity.index == index) { "Duplicate lazy item key: $id" }
            compose(provider, index, "$prefix${identity.token}/")
        }

    fun trim(retained: Set<Int>) {
        val keep = retained + listOfNotNull(pinnedIndex)
        cache.keys.filter { it !in keep }.forEach { index ->
            cache.remove(index)?.let { deactivate(it.key) }
        }
    }

    fun indexOfNode(key: String): Int? = cache.entries.firstOrNull { contains(it.value, key) }?.key

    fun findNode(key: String): Pair<Int, UiNode>? {
        val direct = findKey(provider, key)
        if (direct != null)
            find(item(direct), key)?.let {
                return direct to it
            }
        // Explicit control IDs inside compound rows are a host navigation aid. Ordinary list
        // navigation and scrollToItem do not enumerate item content.
        for (index in 0 until provider.count) {
            find(item(index), key)?.let {
                return index to it
            }
            if (cache.size > 32) trim(setOf(index))
        }
        return null
    }

    private fun findKey(provider: LazyListScope, key: Any): Int? =
        (0 until provider.count).firstOrNull { provider.key(it) == key }

    private fun contains(node: UiNode, key: String): Boolean = find(node, key) != null

    private fun find(node: UiNode, key: String): UiNode? {
        if (node.key == key) return node
        if (node is UiNode.Group)
            for (child in node.children) find(child, key)?.let {
                return it
            }
        return null
    }
}
