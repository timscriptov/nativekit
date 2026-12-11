package com.mcal.ui

import com.mcal.ui.pager.PageSize
import com.mcal.ui.pager.PagerState

internal fun UiScope.rememberPagerState(
    initialPage: Int = 0,
    initialPageOffsetFraction: Float = 0f,
    pageCount: () -> Int,
): PagerState = remember { PagerState(initialPage, initialPageOffsetFraction, pageCount) }
    .also { it.updateCount(pageCount) }

internal fun UiScope.HorizontalPager(
    state: PagerState,
    modifier: Modifier = Modifier.fillMaxSize(),
    pageSize: PageSize = PageSize.Fill,
    pageSpacing: Float = 0f,
    userScrollEnabled: Boolean = true,
    key: ((Int) -> Any)? = null,
    pageContent: UiScope.(Int) -> Unit,
): Unit = pager(state, modifier, pageSize, pageSpacing, userScrollEnabled, key, true, pageContent)

internal fun UiScope.VerticalPager(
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
    lazyPager(state, modifier.clipToBounds(), size, spacing, enabled, horizontal, provider)
}
