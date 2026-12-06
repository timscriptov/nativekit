package com.mcal.ui

import com.mcal.ui.pager.PageSize
import com.mcal.ui.pager.PagerState
import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.UiScene
import kotlin.test.*

class PagerTest {
    private fun scene() = UiScene(UiTextMeasurer { _, _ -> 10f })

    @Test fun horizontalPagesAreViewportSizedLazyAndSnapAfterDragging() {
        val state = PagerState(pageCount = { 10_000 })
        val scene = scene()
        var composed = 0
        var taps = 0
        scene.setContent {
            HorizontalPager(state, Modifier.width(240f).height(160f)) { page ->
                composed++
                Button({ taps++ }, Modifier.fillMaxSize().testTag("page$page")) { Text("$page") }
            }
        }
        scene.prepare(400f, 300f)
        assertTrue(composed <= 4, "Pager eagerly composed $composed pages")
        assertEquals(240f, assertNotNull(scene.bounds("page0")).width)
        assertEquals(160f, assertNotNull(scene.bounds("page0")).height)
        scene.pointerDown(1, 200f, 80f)
        scene.pointerMove(1, 50f, 80f)
        assertTrue(state.isScrollInProgress)
        scene.pointerUp(1, 50f, 80f)
        scene.prepare(400f, 300f)
        assertEquals(1, state.currentPage)
        assertEquals(1, state.settledPage)
        assertEquals(0f, state.currentPageOffsetFraction)
        assertFalse(state.isScrollInProgress)
        assertEquals(0, taps)
        assertEquals(0f, assertNotNull(scene.bounds("page1")).x)
        state.scrollToPage(9999)
        scene.prepare(400f, 300f)
        assertEquals(9999, state.currentPage)
        assertFalse(state.canScrollForward)
    }

    @Test fun stableKeysSurviveInsertionsAndResizingAndPageCountCanBecomeEmpty() {
        var ids = listOf("a", "b", "c")
        val state = PagerState(initialPage = 1, pageCount = { ids.size })
        val scene = scene()
        scene.setContent {
            HorizontalPager(state, key = { ids[it] }) { page ->
                Text(ids[page], Modifier.fillMaxSize().testTag(ids[page]))
            }
        }
        scene.prepare(200f, 120f)
        assertEquals(0f, assertNotNull(scene.bounds("b")).x)
        ids = listOf("new") + ids
        scene.invalidate()
        scene.prepare(300f, 120f)
        assertEquals(2, state.currentPage)
        assertEquals(0f, assertNotNull(scene.bounds("b")).x)
        scene.prepare(0f, 0f)
        scene.prepare(300f, 120f)
        assertEquals(2, state.currentPage)
        assertEquals(0f, assertNotNull(scene.bounds("b")).x)
        ids = emptyList()
        scene.invalidate()
        scene.prepare(300f, 120f)
        assertEquals(0, state.currentPage)
        assertFalse(state.canScrollForward)
        assertFalse(state.canScrollBackward)
    }

    @Test fun verticalFixedPagesSupportProgrammaticScrollWhileUserScrollingIsDisabled() {
        val state = PagerState(pageCount = { 6 })
        val scene = scene()
        scene.setContent {
            VerticalPager(state, Modifier.width(220f).height(250f), PageSize.Fixed(100f),
                pageSpacing = 10f, userScrollEnabled = false) { page ->
                Text("$page", Modifier.fillMaxSize().testTag("page$page"))
            }
        }
        scene.prepare(300f, 300f)
        scene.scrollAt(50f, 50f, 0f, 300f)
        scene.prepare(300f, 300f)
        assertEquals(0, state.currentPage)
        state.scrollToPage(5)
        scene.prepare(300f, 300f)
        assertEquals(5, state.currentPage)
        val last = assertNotNull(scene.bounds("page5"))
        assertEquals(0f, last.y)
        assertEquals(100f, last.height)
    }

    @Test fun trackpadScrollKeepsFractionalPagePositionUntilTheGestureEnds() {
        val state = PagerState(pageCount = { 4 })
        val scene = scene()
        scene.setContent { HorizontalPager(state, Modifier.width(200f).height(100f)) { Text("$it") } }
        scene.prepare(300f, 200f)
        scene.scrollAt(50f, 50f, 130.25f, 0f, precise = true)
        assertTrue(state.isScrollInProgress)
        assertEquals(1, state.currentPage)
        assertEquals(-.34875f, state.currentPageOffsetFraction, .00001f)
        scene.finishScroll()
        scene.prepare(300f, 200f)
        assertEquals(1, state.settledPage)
        assertEquals(0f, state.currentPageOffsetFraction)
    }
    @Test fun changingAKeyedPagerIntoAnOrdinaryListReleasesItsPageConfiguration() {
        val state = PagerState(pageCount = { 4 })
        val scene = scene()
        var paging = true
        scene.setContent {
            if (paging) HorizontalPager(state, Modifier.width(200f).height(100f).testTag("list")) { Text("$it") }
            else LazyRow(Modifier.width(200f).height(100f).testTag("list"), gap = 0f) {
                items(5) { Text("$it", Modifier.width(80f).height(40f).testTag("row$it")) }
            }
        }
        scene.prepare(300f, 200f)
        state.animateScrollToPage(3)
        paging = false
        scene.invalidate()
        scene.prepare(300f, 200f)
        assertFalse(state.isScrollInProgress)
        assertEquals(80f, assertNotNull(scene.bounds("row0")).width)
        scene.scrollAt(50f, 50f, .5f, 0f)
        scene.prepare(300f, 200f)
        assertEquals(-.5f, assertNotNull(scene.bounds("row0")).x)
    }

}
