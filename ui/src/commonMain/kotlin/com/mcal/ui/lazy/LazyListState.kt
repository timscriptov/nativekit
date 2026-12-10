package com.mcal.ui.lazy

/** UI-thread state. The list owns composition, measurement and scrolling implementation. */
public class LazyListState(
    initialFirstVisibleItemIndex: Int = 0,
    initialFirstVisibleItemScrollOffset: Float = 0f,
) {
    init {
        require(initialFirstVisibleItemIndex >= 0)
        require(
            initialFirstVisibleItemScrollOffset.isFinite() &&
                initialFirstVisibleItemScrollOffset >= 0f,
        )
    }

    public var firstVisibleItemIndex: Int = initialFirstVisibleItemIndex
        internal set

    public var firstVisibleItemScrollOffset: Float = initialFirstVisibleItemScrollOffset
        internal set

    public var canScrollForward: Boolean = false
        internal set

    public var canScrollBackward: Boolean = false
        internal set

    public var totalItemsCount: Int = 0
        internal set

    public var firstVisibleItemKey: Any? = null
        internal set
    internal var anchorOffset: Float = initialFirstVisibleItemScrollOffset
    internal var restoredAnchorToken: String? = null

    internal var snapExtent:Float=0f
    internal var snapWheelThreshold:Float=0f
    internal var wheelRemainder:Float=0f
    internal var positionChanged:((Int,Float)->Unit)?=null
    internal var pending: Pair<Int, Float>? =
        initialFirstVisibleItemIndex to initialFirstVisibleItemScrollOffset
    internal var invalidate: () -> Unit = {}

    public fun scrollToItem(index: Int, scrollOffset: Float = 0f) {
        require(index >= 0 && scrollOffset.isFinite() && scrollOffset >= 0f)
        pending = index to scrollOffset
        invalidate()
    }
}

/** Restores the viewport anchor without persisting list content or native resources. */
public val LazyListStateSaver: com.mcal.ui.runtime.UiSaver<LazyListState> = object : com.mcal.ui.runtime.UiSaver<LazyListState> {
    override fun save(value: LazyListState): kotlinx.serialization.json.JsonElement = kotlinx.serialization.json.buildJsonObject {
        put("index", kotlinx.serialization.json.JsonPrimitive(value.firstVisibleItemIndex))
        put("offset", kotlinx.serialization.json.JsonPrimitive(value.firstVisibleItemScrollOffset))
        val token = value.restoredAnchorToken ?: value.firstVisibleItemKey?.let { com.mcal.ui.runtime.stableUiKeyToken(listOf(it)) }
        token?.let { put("key", kotlinx.serialization.json.JsonPrimitive(it)) }
    }
    override fun restore(value: kotlinx.serialization.json.JsonElement): LazyListState {
        val data = value as kotlinx.serialization.json.JsonObject
        val index = (data.getValue("index") as kotlinx.serialization.json.JsonPrimitive).content.toInt()
        val offset = (data.getValue("offset") as kotlinx.serialization.json.JsonPrimitive).content.toFloat()
        return LazyListState(index, offset).also { state ->
            state.restoredAnchorToken = (data["key"] as? kotlinx.serialization.json.JsonPrimitive)?.content
        }
    }
}
