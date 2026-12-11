@file:OptIn(com.mcal.webview.WebViewHostApi::class)

package com.mcal.platform

import com.mcal.capture.CaptureOwner
import com.mcal.input.InputDispatcher
import com.mcal.lifecycle.Lifecycle
import com.mcal.lifecycle.LifecycleState
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.UiScene
import com.mcal.webview.WebViewOwner
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.*

class WindowCompositionOwnerTest {
    @Test fun windowAttachesCompositionContextAndRetainsItsFinalSavedSnapshot() = runTest {
        val lifecycle = Lifecycle()
        val scene = UiScene(UiTextMeasurer { _, _ -> 1f })
        val window = ApplicationWindow(scene, InputDispatcher(), backgroundScope, lifecycle, requestClose = {})
        assertSame(window.captureOwner, window.scope.coroutineContext[CaptureOwner])
        assertSame(window.webViews, window.scope.coroutineContext[WebViewOwner])
        assertTrue("ui" in window.savedStateRegistry.save())
        window.savedStateRegistry.register("sample") { JsonPrimitive(42) }
        window.saveStateBeforeClose()
        val expected = window.saveState()
        lifecycle.moveTo(LifecycleState.Destroyed)
        scene.closeAndJoin()
        assertEquals(expected, window.saveState())
        assertTrue(expected.contains("sample"))
    }
}
