@file:OptIn(com.mcal.ui.InternalUiApi::class)
package com.mcal.ui

import com.mcal.ui.foundation.lazy.LazyColumn
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.layout.Alignment
import com.mcal.ui.layout.Arrangement
import com.mcal.ui.lazy.LazyListState
import com.mcal.ui.pager.PagerState
import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiCanvas
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.Composable
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.runtime.mutableStateOf
import com.mcal.ui.semantics.UiAccessibilityAction
import com.mcal.ui.semantics.UiAccessibilityRequest
import com.mcal.ui.theme.UiTextStyle
import com.mcal.ui.unit.dp
import com.mcal.ui.widget.UiImage
import kotlin.test.*

// Deliberately ordinary extracted functions: no UiScope/other UI receiver appears here.
@Composable
private fun ExtractedLabel(text: String, modifier: Modifier = Modifier) { Text(text, modifier) }

@Composable
private fun ExtractedControls(value: String, onChange: (String) -> Unit, checked: Boolean, onChecked: (Boolean) -> Unit, onApply: () -> Unit) {
    Column(Modifier.width(180.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(80.dp).testTag("box"), contentAlignment = Alignment.BottomEnd) {
            ExtractedLabel("nested", Modifier.testTag("nested"))
        }
        Button(onApply, Modifier.height(48.dp).testTag("apply")) { ExtractedLabel("apply") }
        TextField(value, onChange, Modifier.height(56.dp).testTag("editor"),
            label = { ExtractedLabel("Name") }, placeholder = { ExtractedLabel("Type") })
        Switch(checked, onChecked, Modifier.testTag("check"))
        ScrollableTabRow(Modifier.width(180.dp).height(48.dp), tabWidth = 120.dp) {
            Tab(true, {}, Modifier.testTag("firstTab")) { ExtractedLabel("first") }
            Tab(false, {}, Modifier.testTag("secondTab")) { ExtractedLabel("second") }
        }
    }
}

@Composable
private fun ExtractedLazyRows(state: LazyListState, onItem: (Int) -> Unit) {
    LazyColumn(Modifier.width(120.dp).height(60.dp), state, Arrangement.spacedBy(0.dp)) {
        item(key = "heading") { ExtractedLabel("Heading", Modifier.height(20.dp)) }
        itemsIndexed((0 until 100).toList(), key = { _, value -> value }) { index, value ->
            onItem(index)
            ExtractedLabel("Item $value", Modifier.height(20.dp).testTag("row:$value"))
        }
    }
}

@Composable
private fun ExtractedPager(state: PagerState, onPage: (Int) -> Unit) {
    HorizontalPager(state, Modifier.width(120.dp).height(80.dp)) { page ->
        onPage(page)
        Box(Modifier.fillMaxSize().testTag("page:$page")) { ExtractedLabel("Page $page") }
    }
}

class ComposableWidgetsTest {
    private class Canvas : UiCanvas {
        data class TextCall(val text: String, val style: UiTextStyle, val color: Int)
        val text = mutableListOf<TextCall>()
        override fun pushClip(rect: UiRect) {}
        override fun popClip() {}
        override fun roundRect(rect: UiRect, radius: Float, color: Int) {}
        override fun strokeRoundRect(rect: UiRect, radius: Float, width: Float, color: Int) {}
        override fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float, color: Int) {}
        override fun glassRect(rect: UiRect, radius: Float, tint: Int) {}
        override fun image(image: UiImage, rect: UiRect, tint: Int) {}
        override fun image(image: UiImage, rect: UiRect, tint: Int, source: UiRect, cornerRadius: Float) {}
        override fun text(text: String, x: Float, y: Float, style: UiTextStyle, color: Int) { this.text.add(TextCall(text, style, color)) }
    }
    private fun scene() = UiScene(UiTextMeasurer { text, _ -> text.length * 8f })

    @Test fun ordinaryExtractedWidgetsKeepChildGeometryContextualStylesSlotsAndActions() {
        val scene = scene(); val text = mutableStateOf("initial"); val checked = mutableStateOf(false); var clicks = 0
        try {
            scene.setComposableContent { ExtractedControls(text.value, { text.value = it }, checked.value, { checked.value = it }, { clicks++ }) }
            scene.prepare(240f, 400f)
            val box = assertNotNull(scene.bounds("box")); val nested = assertNotNull(scene.bounds("nested"))
            assertEquals(box.right, nested.right, .01f); assertEquals(box.bottom, nested.bottom, .01f)
            assertEquals("Name", scene.semantics().single { it.key == "editor" }.label)
            assertEquals(120f, assertNotNull(scene.bounds("firstTab")).width)
            val canvas = Canvas(); scene.draw(canvas)
            val label = canvas.text.single { it.text == "apply" }
            assertEquals(scene.theme.typography.label, label.style)
            assertEquals(scene.theme.colors.onPrimary, label.color)
            assertTrue(scene.performAccessibilityAction(UiAccessibilityRequest("apply", UiAccessibilityAction.Activate)))
            assertEquals(1, clicks)
            assertTrue(scene.performAccessibilityAction(UiAccessibilityRequest("editor", UiAccessibilityAction.SetText, text = "changed")))
            assertEquals("changed", text.value)
            assertTrue(scene.performAccessibilityAction(UiAccessibilityRequest("check", UiAccessibilityAction.Activate)))
            assertTrue(checked.value)
        } finally { scene.close() }
    }

    @Test fun lazyBuilderInvokesReceiverFreeItemBodiesOnlyInTheirRealizedChildContexts() {
        val scene = scene(); val state = LazyListState(); val seen = mutableSetOf<Int>()
        try {
            scene.setComposableContent { ExtractedLazyRows(state) { seen.add(it) } }
            scene.prepare(120f, 60f)
            assertEquals(101, state.totalItemsCount)
            assertNotNull(scene.bounds("row:0")); assertTrue(0 in seen)
            assertTrue(seen.size < 100, "Registering data must not compose every item body")
            state.scrollToItem(40); scene.prepare(120f, 60f)
            assertEquals(40, state.firstVisibleItemIndex)
            assertNotNull(scene.bounds("row:39")); assertTrue(39 in seen)
        } finally { scene.close() }
    }

    @Test fun pagerInvokesOrdinaryPageFunctionsWithTheCorrectPageAndChildPlacement() {
        val scene = scene(); val state = PagerState(pageCount = { 4 }); val seen = mutableSetOf<Int>()
        try {
            scene.setComposableContent { ExtractedPager(state) { seen.add(it) } }
            scene.prepare(120f, 80f)
            assertTrue(0 in seen); assertEquals(120f, assertNotNull(scene.bounds("page:0")).width)
            state.scrollToPage(2); scene.prepare(120f, 80f)
            assertEquals(2, state.currentPage); assertTrue(2 in seen)
            assertEquals(120f, assertNotNull(scene.bounds("page:2")).width)
        } finally { scene.close() }
    }
}
