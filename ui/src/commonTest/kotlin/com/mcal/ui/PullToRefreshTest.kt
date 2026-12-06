package com.mcal.ui

import com.mcal.ui.lazy.LazyListState
import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.UiScene
import kotlin.test.*

class PullToRefreshTest {
    @Test fun refreshBeginsOnlyAtTheTopAndReleaseTriggersExactlyOnce() {
        val scene = UiScene(UiTextMeasurer { _, _ -> 10f })
        val state = PullToRefreshState()
        val list = LazyListState()
        var refreshing = false
        var refreshes = 0
        var clicks = 0
        scene.setContent {
            PullToRefreshBox(refreshing, { refreshes++; refreshing = true },
                Modifier.width(240f).height(300f), state) {
                LazyColumn(Modifier.fillMaxSize(), list, gap = 0f) {
                    items(100) { Button({ clicks++ }, Modifier.fillMaxWidth().height(50f).testTag("row$it")) { Text("$it") } }
                }
            }
        }
        scene.prepare(300f, 400f)
        list.scrollToItem(4)
        scene.prepare(300f, 400f)
        scene.pointerDown(1, 80f, 20f)
        scene.pointerMove(1, 80f, 120f)
        assertEquals(0f, state.distanceFraction)
        scene.pointerUp(1, 80f, 120f)
        assertEquals(0, refreshes)
        list.scrollToItem(0)
        scene.prepare(300f, 400f)
        scene.pointerDown(2, 80f, 20f)
        scene.pointerMove(2, 80f, 200f)
        assertTrue(state.readyToRefresh)
        assertTrue(state.isDragging)
        scene.pointerUp(2, 80f, 200f)
        scene.pointerUp(2, 80f, 200f)
        assertEquals(1, refreshes)
        assertEquals(0, clicks)
        scene.prepare(300f, 400f)
        scene.pointerDown(3, 80f, 20f)
        scene.pointerMove(3, 80f, 250f)
        scene.pointerUp(3, 80f, 250f)
        assertEquals(1, refreshes)
    }

    @Test fun cancelledHorizontalAndRetractedDragsNeverRefresh() {
        val scene = UiScene(UiTextMeasurer { _, _ -> 10f })
        val state = PullToRefreshState()
        var refreshes = 0
        scene.setContent { PullToRefreshBox(false, { refreshes++ }, Modifier.fillMaxSize(), state) { Text("Empty") } }
        scene.prepare(300f, 400f)
        scene.pointerDown(1, 20f, 20f)
        scene.pointerMove(1, 250f, 30f)
        scene.pointerUp(1, 250f, 30f)
        assertEquals(0f, state.distanceFraction)
        scene.pointerDown(2, 20f, 20f)
        scene.pointerMove(2, 20f, 250f)
        assertTrue(state.readyToRefresh)
        scene.cancelPointer()
        assertEquals(0f, state.distanceFraction)
        scene.pointerDown(3, 20f, 20f)
        scene.pointerMove(3, 20f, 250f)
        scene.pointerMove(3, 20f, 30f)
        scene.pointerUp(3, 20f, 30f)
        assertEquals(0, refreshes)
    }
}
