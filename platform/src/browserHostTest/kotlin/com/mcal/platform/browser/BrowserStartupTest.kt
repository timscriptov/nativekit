package com.mcal.platform.browser

import kotlinx.browser.document
import kotlin.test.*

class BrowserStartupTest {
    @AfterTest fun cleanUp() { document.getElementById("nativekit-startup")?.remove() }

    @Test fun startupReadyRemovesLoadingUi() {
        val panel = document.createElement("div").apply { id = "nativekit-startup" }
        document.body!!.appendChild(panel)
        browserStartupReady()
        assertNull(document.getElementById("nativekit-startup"))
    }

    @Test fun failureAfterStartupCreatesOneAccessibleRetryWithoutTechnicalDetails() {
        browserStartupFailed(); browserStartupFailed()
        assertEquals(1, document.querySelectorAll("#nativekit-startup").length)
        val panel = document.getElementById("nativekit-startup")!!
        assertEquals("alert", panel.getAttribute("role"))
        assertEquals("Could not open the application. Please try again.", panel.querySelector("p")?.textContent)
        val retry = panel.querySelector("button")!!
        assertEquals("Try again", retry.textContent)
        assertEquals(retry, document.activeElement)
    }
}
