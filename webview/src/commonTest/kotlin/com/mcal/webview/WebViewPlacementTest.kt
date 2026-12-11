package com.mcal.webview

import com.mcal.ui.geometry.UiRect
import kotlin.test.*

class WebViewPlacementTest {
    @Test fun scrollClipKeepsDocumentBoundsAndDoesNotStealFocusOnEveryLayout() {
        val view = FakeWebView(); val surface = WebViewSurface(view)
        val observation = surface.observeFocus {}
        val bounds = UiRect(-20f,30f,400f,300f)
        val clip = UiRect(0f,30f,200f,100f)
        surface.place(bounds,clip,true,true)
        surface.place(bounds,clip,true,true)
        assertEquals(WebViewBounds(-20f,30f,400f,300f),view.lastBounds)
        assertEquals(WebViewBounds(0f,30f,200f,100f),view.lastClip)
        assertEquals(1,view.focusRequests)
        surface.place(bounds,clip,false,false)
        assertFalse(view.visibleValue)
        assertEquals(1,view.focusClears)
        observation.close();surface.close();surface.close()
        assertEquals(1,view.closes)
    }

    @Test fun focusObservationDetachesBeforeLateNativeEvents() {
        val view = FakeWebView();val surface = WebViewSurface(view);var events=0
        val observation=surface.observeFocus{events++}
        view.signalFocus(true);assertEquals(1,events)
        observation.close();view.signalFocus(false);assertEquals(1,events)
        surface.close();view.signalFocus(true);assertEquals(1,events)
    }

    @Test fun malformedBoundsAndUnsafeUrlsFailBeforeNativeCalls() {
        assertFailsWith<IllegalArgumentException>{WebViewBounds(0f,0f,-1f,1f)}
        assertFailsWith<IllegalArgumentException>{WebViewBounds(Float.NaN,0f,1f,1f)}
        listOf("file:///etc/passwd","javascript:alert(1)","https://example.test/\n").forEach { url ->
            assertFailsWith<IllegalArgumentException>{checkUrl(url)}
        }
        checkUrl("https://example.test/")
    }
}
