@file:OptIn(com.mcal.ui.InternalUiApi::class)

package com.mcal.ui

import com.mcal.ui.layout.Arrangement
import com.mcal.ui.pager.PagerState
import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.Composable
import com.mcal.ui.runtime.DisposableEffect
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.runtime.mutableStateOf
import com.mcal.ui.unit.dp
import kotlin.test.*

private enum class IdentityModal { Alert, Dropdown, Context, Sheet }

@Composable
private fun IdentityModalBody(id: String, events: MutableList<String>) {
    DisposableEffect(Unit) {
        events.add("start:$id")
        onDispose { events.add("stop:$id") }
    }
    Text(id)
}

// Deliberately no testTag or application key on any of these modal declarations.
@Composable
private fun IdentityModalPanel(kind: IdentityModal, id: String, events: MutableList<String>, dismiss: () -> Unit) {
    when (kind) {
        IdentityModal.Alert -> AlertDialog(dismiss,
            confirmButton = { Text("Confirm") }, title = { Text("Title $id") },
            text = { IdentityModalBody(id, events) })
        IdentityModal.Dropdown -> DropdownMenu(true, dismiss, "anchor") { IdentityModalBody(id, events) }
        IdentityModal.Context -> ContextMenu(dismiss, "anchor", itemCount = 1, label = id) { IdentityModalBody(id, events) }
        IdentityModal.Sheet -> BottomSheet(dismiss, 220.dp) { IdentityModalBody(id, events) }
    }
}

private val identityMonths = (1..12).map { "Month $it" }

@Composable
private fun IdentityStatefulPanel(id: String, pager: PagerState, publishRefresh: (PullToRefreshState) -> Unit) {
    Column(Modifier.width(280.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        HorizontalPager(pager, Modifier.width(280.dp).height(60.dp)) { page -> Text("$id:$page") }
        DatePicker(UiDate(1, 1, 2024), {}, identityMonths, minimumYear = 2024, maximum = UiDate(31, 12, 2025))
        PullToRefreshBox(false, {}, Modifier.width(280.dp).height(60.dp), indicator = { state, _ ->
            publishRefresh(state)
        }) { Text("Refresh $id") }
    }
}

/** Exercises public delegates that generate legacy backend node/effect identities internally. */
class ComposableWidgetIdentityTest {
    private fun scene() = UiScene(UiTextMeasurer { text, _ -> text.length * 8f })

    @Test fun twoCallsOfEachModalFacadeKeepDistinctIdentityAndDisposeOnlyTheRemovedCall() {
        for (kind in IdentityModal.entries) {
            val scene = scene(); val events = mutableListOf<String>(); val dismissed = mutableListOf<String>()
            val firstVisible = mutableStateOf(true)
            try {
                scene.setComposableContent {
                    Button({}, Modifier.width(80.dp).height(32.dp).testTag("anchor")) { Text("Anchor") }
                    if (firstVisible.value) IdentityModalPanel(kind, "first", events) { dismissed.add("first") }
                    IdentityModalPanel(kind, "second", events) { dismissed.add("second") }
                }
                scene.prepare(800f, 600f)
                assertEquals(2, scene.modalCount, "$kind must retain both declarations")
                val before = scene.diagnosticTree()
                assertFalse(before.truncated, "$kind diagnostic traversal must include both modal trees")
                val keys = before.nodes.filter { it.type == "Dialog" }.map { it.key }
                assertEquals(2, keys.size); assertEquals(2, keys.toSet().size, "$kind backend identities collided")
                assertEquals(listOf("start:first", "start:second"), events, "$kind effect attachments collided")
                assertTrue(scene.dismissModal()); assertEquals(listOf("second"), dismissed)
                firstVisible.value = false; scene.prepare(800f, 600f)
                assertEquals(1, scene.modalCount)
                val retained = scene.diagnosticTree().nodes.single { it.type == "Dialog" }.key
                assertTrue(retained in keys, "$kind unrelated call must keep its previous backend identity")
                assertEquals(listOf("start:first", "start:second", "stop:first"), events)
                assertTrue(scene.dismissModal()); assertEquals(listOf("second", "second"), dismissed)
            } finally { scene.close(); scene.close() }
            assertEquals(listOf("start:first", "start:second", "stop:first", "stop:second"), events, kind.toString())
        }
    }

    @Test fun repeatedPagerDatePickerAndRefreshFacadesKeepIndependentStateWithoutAppKeys() {
        val scene = scene(); val firstVisible = mutableStateOf(true)
        val leftPager = PagerState(pageCount = { 3 }); val rightPager = PagerState(pageCount = { 3 })
        var leftRefresh: PullToRefreshState? = null; var rightRefresh: PullToRefreshState? = null
        try {
            scene.setComposableContent {
                Row(Modifier.width(600.dp).height(480.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (firstVisible.value) IdentityStatefulPanel("left", leftPager) { leftRefresh = it }
                    IdentityStatefulPanel("right", rightPager) { rightRefresh = it }
                }
            }
            scene.prepare(600f, 480f)
            val before = scene.diagnosticTree(); assertFalse(before.truncated)
            // One pager and three date wheels per panel, all created through the public facade.
            val lazyKeys = before.nodes.filter { it.type == "LazyList" }.map { it.key }
            assertEquals(8, lazyKeys.size); assertEquals(8, lazyKeys.toSet().size)
            val refreshKeys = before.nodes.filter { it.type == "Refresh" }.map { it.key }
            assertEquals(2, refreshKeys.size); assertEquals(2, refreshKeys.toSet().size)
            val originalLeft = assertNotNull(leftRefresh); val originalRight = assertNotNull(rightRefresh)
            assertNotSame(originalLeft, originalRight, "Default remembered refresh states must belong to separate call sites")
            leftPager.scrollToPage(2); scene.prepare(600f, 480f)
            assertEquals(2, leftPager.currentPage); assertEquals(0, rightPager.currentPage)
            val labels = scene.semantics().map { it.label }
            assertTrue("left:2" in labels); assertTrue("right:0" in labels)
            assertSame(originalLeft, leftRefresh); assertSame(originalRight, rightRefresh)
            firstVisible.value = false; scene.prepare(600f, 480f)
            val after = scene.diagnosticTree(); assertFalse(after.truncated)
            val retainedLazy = after.nodes.filter { it.type == "LazyList" }.map { it.key }
            assertEquals(4, retainedLazy.size); assertTrue(retainedLazy.all { it in lazyKeys })
            val retainedRefresh = after.nodes.single { it.type == "Refresh" }.key
            assertTrue(retainedRefresh in refreshKeys)
            assertSame(originalRight, rightRefresh); assertEquals(0, rightPager.currentPage)
        } finally { scene.close() }
    }
}
