package com.mcal.ui.pager

import com.mcal.ui.lazy.LazyListState
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/** State belongs to one UI owner. Page count may change when the data source changes. */
public class PagerState(
    initialPage: Int = 0,
    initialPageOffsetFraction: Float = 0f,
    pageCount: () -> Int,
) {
    init {
        require(initialPage >= 0)
        require(initialPageOffsetFraction.isFinite() && initialPageOffsetFraction in -.5f.. .5f)
    }

    private var count = pageCount
    public val pageCount: Int get() = count().also { require(it >= 0) }
    public var currentPage: Int = initialPage
        private set
    public var settledPage: Int = initialPage
        private set
    public var targetPage: Int = initialPage
        private set
    public var currentPageOffsetFraction: Float = initialPageOffsetFraction
        private set
    public var isScrollInProgress: Boolean = false
        private set
    public val canScrollBackward: Boolean get() = currentPage + currentPageOffsetFraction > 0f
    public val canScrollForward: Boolean get() = currentPage + currentPageOffsetFraction < pageCount - 1f

    internal val list = LazyListState(initialPage)
    internal var invalidate: () -> Unit = {}
    private var owner: Any? = null
    internal fun attach(value: Any) {
        check(owner == null || owner === value) { "A PagerState cannot belong to two pagers" }
        owner = value
    }
    internal fun detach() {
        endGesture(cancelled = true)
        animation = null
        quietTime = null
        isScrollInProgress = false
        owner = null
        invalidate = {}
    }
    private var extent = 0f
    private var initial = true
    private var animation: Animation? = null
    private var quietTime: Float? = null
    private data class Animation(val start: Float, val end: Float, var seconds: Float = 0f)
    internal val needsFrame: Boolean get() = animation != null || quietTime != null

    internal fun updateCount(provider: () -> Int) { count = provider }

    /** Requests a position; the next layout resolves its size and stable item key. */
    public fun scrollToPage(page: Int, pageOffsetFraction: Float = 0f) {
        require(page >= 0 && pageOffsetFraction.isFinite() && pageOffsetFraction in -.5f.. .5f)
        animation = null
        quietTime = null
        isScrollInProgress = false
        val position = (page + pageOffsetFraction).coerceIn(0f, (pageCount - 1).coerceAtLeast(0).toFloat())
        initial = false
        request(position)
        positionChanged(position)
        invalidate()
    }

    /** Driven by the scene's frame clock; user input cancels an ongoing transition. */
    public fun animateScrollToPage(page: Int) {
        require(page >= 0)
        val target = page.coerceAtMost((pageCount - 1).coerceAtLeast(0))
        if (extent <= 0f || target == currentPage && currentPageOffsetFraction == 0f) {
            scrollToPage(target)
            return
        }
        animation = Animation(currentPage + currentPageOffsetFraction, target.toFloat())
        targetPage = target
        quietTime = null
        isScrollInProgress = true
        invalidate()
    }

    internal fun measure(pageExtent: Float) {
        if (pageExtent <= 0f) return
        if (extent != pageExtent) {
            extent = pageExtent
            // Preserve a keyed anchor from lazy-list data updates, including insertions before it.
            val pending = list.pending
            val anchor = if (initial) currentPage + currentPageOffsetFraction
                else pending?.let { it.first + if (list.snapExtent > 0f) it.second / list.snapExtent else 0f }
                    ?: (currentPage + currentPageOffsetFraction)
            request(anchor)
        }
        initial = false
        list.snapExtent = extent
        list.snapWheelThreshold = minOf(extent, 48f)
        list.positionChanged = { first, offset -> positionChanged(first + offset / extent) }
        if (pageCount == 0) positionChanged(0f)
    }

    private fun request(position: Float) {
        val bounded = position.coerceIn(0f, (pageCount - 1).coerceAtLeast(0).toFloat())
        val first = floor(bounded).toInt()
        list.scrollToItem(first, (bounded - first) * extent)
    }

    private fun positionChanged(position: Float) {
        val bounded = position.coerceIn(0f, (pageCount - 1).coerceAtLeast(0).toFloat())
        val page = bounded.roundToInt()
        val fraction = bounded - page
        val changed = currentPage != page || abs(currentPageOffsetFraction - fraction) > .00001f
        currentPage = page
        currentPageOffsetFraction = fraction
        if (animation == null) targetPage = page
        if (!isScrollInProgress) settledPage = page
        if (changed) invalidate()
    }

    internal fun beginGesture(preciseScroll: Boolean = false) {
        animation = null
        quietTime = if (preciseScroll) 0f else null
        if (!isScrollInProgress) { isScrollInProgress = true; invalidate() }
    }

    internal fun endGesture(cancelled: Boolean = false) {
        if (!isScrollInProgress || animation != null) return
        quietTime = null
        // Cancel settles the displaced page, without invoking any page-content click.
        val target = currentPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
        request(target.toFloat())
        isScrollInProgress = false
        settledPage = target
        targetPage = target
        if (cancelled) list.wheelRemainder = 0f
        invalidate()
    }

    internal fun advance(seconds: Float, motionEnabled: Boolean) {
        val dt = seconds.coerceIn(0f, .1f)
        quietTime?.let { quietTime = it + dt; if (it + dt >= .12f) endGesture() }
        animation?.let { value ->
            value.seconds += dt
            val t = if (motionEnabled) (value.seconds / .25f).coerceAtMost(1f) else 1f
            val eased = 1f - (1f - t) * (1f - t) * (1f - t)
            request(value.start + (value.end - value.start) * eased)
            if (t >= 1f) {
                animation = null
                isScrollInProgress = false
                positionChanged(value.end)
                settledPage = currentPage
            }
            invalidate()
        }
    }
}

public sealed interface PageSize {
    public data object Fill : PageSize
    public data class Fixed(public val size: Float) : PageSize {
        init { require(size.isFinite() && size > 0f) }
    }
}
