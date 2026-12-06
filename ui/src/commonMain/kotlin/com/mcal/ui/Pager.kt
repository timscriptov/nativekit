package com.mcal.ui

import com.mcal.ui.pager.PageSize
import com.mcal.ui.pager.PagerState
import com.mcal.ui.widget.UiNode

public fun UiScope.rememberPagerState(
    initialPage: Int = 0,
    initialPageOffsetFraction: Float = 0f,
    pageCount: () -> Int,
): PagerState = remember { PagerState(initialPage, initialPageOffsetFraction, pageCount) }
    .also { it.updateCount(pageCount) }

public fun UiScope.HorizontalPager(
    state: PagerState,
    modifier: Modifier = Modifier.fillMaxSize(),
    pageSize: PageSize = PageSize.Fill,
    pageSpacing: Float = 0f,
    userScrollEnabled: Boolean = true,
    key: ((Int) -> Any)? = null,
    pageContent: UiScope.(Int) -> Unit,
): Unit = pager(state, modifier, pageSize, pageSpacing, userScrollEnabled, key, true, pageContent)

public fun UiScope.VerticalPager(
    state: PagerState,
    modifier: Modifier = Modifier.fillMaxSize(),
    pageSize: PageSize = PageSize.Fill,
    pageSpacing: Float = 0f,
    userScrollEnabled: Boolean = true,
    key: ((Int) -> Any)? = null,
    pageContent: UiScope.(Int) -> Unit,
): Unit = pager(state, modifier, pageSize, pageSpacing, userScrollEnabled, key, false, pageContent)

private fun UiScope.pager(
    state: PagerState,
    modifier: Modifier,
    size: PageSize,
    spacing: Float,
    enabled: Boolean,
    key: ((Int) -> Any)?,
    horizontal: Boolean,
    content: UiScope.(Int) -> Unit,
) {
    require(spacing.isFinite() && spacing >= 0f)
    val provider: com.mcal.ui.lazy.LazyListScope.() -> Unit = {
        items(state.pageCount, key = key, itemContent = content)
    }
    if (horizontal) LazyRow(modifier.clipToBounds(), state.list, spacing, content = provider)
    else LazyColumn(modifier.clipToBounds(), state.list, spacing, content = provider)
    val node = children.last() as UiNode.LazyList
    state.attach(node.runtime)
    node.runtime.pager = state
    node.runtime.pageSize = size
    node.runtime.userScrollEnabled = enabled
    state.invalidate = ::invalidateScene
}
