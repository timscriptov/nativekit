package com.mcal.ui

/** UI-owned gesture state. The view model owns isRefreshing and the refresh operation. */
public class PullToRefreshState {
    public var distanceFraction: Float = 0f
        private set
    public var isDragging: Boolean = false
        private set
    public val readyToRefresh: Boolean get() = distanceFraction >= 1f
    internal var invalidate: () -> Unit = {}
    private var distance = 0f
    private var threshold = 80f
    private var refreshing = false
    private var enabled = true
    private var refresh: () -> Unit = {}

    internal fun configure(isRefreshing: Boolean, enabled: Boolean, threshold: Float, onRefresh: () -> Unit) {
        require(threshold.isFinite() && threshold > 0f)
        this.threshold = threshold
        this.refreshing = isRefreshing
        this.enabled = enabled
        this.refresh = onRefresh
        if (!enabled || isRefreshing) cancel()
    }

    /** dy is unconsumed finger movement: positive moves down from the top boundary. */
    internal fun pull(dy: Float): Float {
        if (!enabled || refreshing || !dy.isFinite()) return 0f
        val old = distance
        distance = (distance + dy * .5f).coerceIn(0f, threshold * 2f)
        if (distance == old) return 0f
        isDragging = true
        distanceFraction = distance / threshold
        invalidate()
        return (distance - old) * 2f
    }

    internal fun release() {
        val trigger = isDragging && readyToRefresh && enabled && !refreshing
        cancel()
        if (trigger) refresh()
    }

    internal fun cancel() {
        if (!isDragging && distance == 0f) return
        distance = 0f
        distanceFraction = 0f
        isDragging = false
        invalidate()
    }
}

internal fun UiScope.rememberPullToRefreshState(): PullToRefreshState = remember { PullToRefreshState() }

/**
 * Consumes only unhandled downward drags at the top of its scrollable content.
 * Horizontal gestures, ordinary scrolling, cancellation and nested lists retain their owners.
 */
internal fun UiScope.PullToRefreshBox(
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier.fillMaxSize(),
    state: PullToRefreshState = rememberPullToRefreshState(),
    enabled: Boolean = true,
    threshold: Float = 80f,
    indicator: UiScope.(PullToRefreshState, Boolean) -> Unit = { value, loading ->
        if (loading) Skeleton(Modifier.fillMaxWidth().height(4f), radius = 2f)
        else if (value.distanceFraction > 0f)
            LinearProgressIndicator(value.distanceFraction.coerceAtMost(1f), Modifier.fillMaxWidth().height(4f))
    },
    content: UiScope.() -> Unit,
) {
    state.configure(isRefreshing, enabled, threshold, onRefresh)
    state.invalidate = ::invalidateScene
    refreshGroup(modifier.clipToBounds(), state, content) { indicator(state, isRefreshing) }
}
