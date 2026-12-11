@file:OptIn(com.mcal.ui.InternalUiApi::class, WebViewHostApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.webview

import com.mcal.lifecycle.Lifecycle
import com.mcal.lifecycle.LifecycleState
import com.mcal.ui.Modifier
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.Composable
import com.mcal.ui.runtime.UiCompositionOwner
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.runtime.mutableStateOf
import com.mcal.ui.unit.dp
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@Composable
private fun ExtractedOwnedWebPanel(owner: WebViewOwner, decision: NavigationDecision, controller: (WebView) -> Unit) {
    WebView(owner, Modifier.size(40.dp), navigation = { decision }, view = controller)
}

@Composable
private fun ExtractedSuppliedWebPanel(controller: WebView) { WebView(controller, Modifier.size(32.dp)) }

class ComposableWebViewTest {
    @Test fun ordinaryOwnerCallSitesRetainIndependentControllersUpdateCallbacksAndJoinRemoval() = runTest {
        val host = FakeHost(StandardTestDispatcher(testScheduler))
        val backends = mutableListOf<FakeWebView>()
        val navigations = mutableListOf<(NavigationRequest) -> NavigationDecision>()
        val owner = WebViewOwner(host) { _, _, navigation, _ ->
            navigations.add(navigation); FakeWebView().also(backends::add)
        }
        val lifecycle = Lifecycle(LifecycleState.Started)
        val scene = UiScene(UiTextMeasurer { _, _ -> 8f })
        scene.attachOwner(UiCompositionOwner(lifecycle, coroutineContext))
        val firstVisible = mutableStateOf(true)
        val decision = mutableStateOf(NavigationDecision.Allow)
        var first: WebView? = null; var second: WebView? = null
        try {
            scene.setComposableContent {
                if (firstVisible.value) ExtractedOwnedWebPanel(owner, decision.value) { first = it }
                ExtractedOwnedWebPanel(owner, decision.value) { second = it }
            }
            scene.prepare(100f, 100f); runCurrent()
            assertEquals(2, backends.size)
            assertNotSame(assertNotNull(first), assertNotNull(second))
            assertTrue(backends.all { it.visibleValue && it.lastBounds?.width == 40f })
            assertTrue(scene.nativeSurfaceAt(10f, 10f))
            val retained = second
            decision.value = NavigationDecision.Cancel
            scene.prepare(100f, 100f); runCurrent()
            val request = NavigationRequest("https://example.test/", true, true)
            assertTrue(navigations.all { it(request) == NavigationDecision.Cancel })
            assertEquals(2, backends.size); assertSame(retained, second)
            firstVisible.value = false
            scene.prepare(100f, 100f); runCurrent()
            assertEquals(1, backends[0].closes); assertTrue(backends[0].joined)
            assertEquals(0, backends[1].closes); assertSame(retained, second)
        } finally { scene.closeAndJoin(); owner.closeAndJoin() }
        assertTrue(backends.all { it.closes == 1 && it.joined })
        assertTrue(host.disposalCallbacks.isEmpty())
    }

    @Test fun ordinarySuppliedControllerEntryPreservesPlacementAndSceneOwnedFinalization() = runTest {
        val backend = FakeWebView()
        val scene = UiScene(UiTextMeasurer { _, _ -> 8f })
        scene.attachOwner(UiCompositionOwner(Lifecycle(LifecycleState.Started), coroutineContext))
        try {
            scene.setComposableContent { ExtractedSuppliedWebPanel(backend) }
            scene.prepare(80f, 80f); runCurrent()
            assertEquals(WebViewBounds(0f, 0f, 32f, 32f), backend.lastBounds)
            assertTrue(backend.visibleValue)
        } finally { scene.closeAndJoin() }
        assertEquals(1, backend.closes); assertTrue(backend.joined)
    }
}
