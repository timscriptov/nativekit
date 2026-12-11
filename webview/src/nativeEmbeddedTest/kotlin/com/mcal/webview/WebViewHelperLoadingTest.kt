@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, WebViewHostApi::class)
package com.mcal.webview

import kotlinx.cinterop.*
import kotlin.test.*

private fun helperVersionOne(): UInt = 1u
private fun helperVersionTwo(): UInt = 2u
private class FakeHelper(private val missing: String? = null, private val wrongVersion: Boolean = false) : WebViewHelperHandle {
    var discarded = 0
    override fun symbol(name: String): COpaquePointer? {
        if (name == missing) return null
        // Only version is called by table construction; other exports are checked as addresses.
        return if (wrongVersion && name.endsWith("abi_version")) staticCFunction(::helperVersionTwo).reinterpret<ByteVar>()
            else staticCFunction(::helperVersionOne).reinterpret<ByteVar>()
    }
    override fun discard() { discarded++ }
}
class WebViewHelperLoadingTest {
    @Test fun missingLibraryIsTypedAndDoesNotPinAFailedPath() {
        var attempts = 0
        val libraries = PinnedWebViewHelpers { attempts++; null }
        assertFailsWith<WebViewUnsupportedException> { libraries.load("/missing/helper", "libnativekit_webview.so", false) }
        assertEquals(2, attempts); assertEquals(0, libraries.retainedHandles)
    }
    @Test fun wrongVersionAndPartialTablesAreReleasedBeforeFallback() {
        for (bad in listOf(FakeHelper(wrongVersion = true), FakeHelper(missing = "nk_webview_finished"))) {
            val good = FakeHelper()
            val libraries = PinnedWebViewHelpers { name -> if (name.startsWith('/')) bad else good }
            libraries.load("/sdk", "libnativekit_webview.so", false)
            assertEquals(1, bad.discarded); assertEquals(0, good.discarded); assertEquals(1, libraries.retainedHandles)
        }
    }
    @Test fun gtkRequirementsAreCheckedBeforeAnyOpaqueHostCanBeUsed() {
        val partial = FakeHelper(missing = "nk_gtk_host_renderer_release")
        val libraries = PinnedWebViewHelpers { partial }
        assertFailsWith<WebViewUnsupportedException> { libraries.load(null, "libnativekit_webview.so", true) }
        assertEquals(1, partial.discarded); assertEquals(0, libraries.retainedHandles)
    }
    @Test fun successfulLibrariesRemainPinnedAndRepeatedLoadsReuseTheirHandle() {
        var opens = 0; val handle = FakeHelper()
        val libraries = PinnedWebViewHelpers { opens++; handle }
        val first = libraries.load("/sdk", "libnativekit_webview.so", false)
        libraries.load("/sdk", "libnativekit_webview.so", true)
        assertEquals(1, opens); assertEquals(0, handle.discarded); assertEquals(1, libraries.retainedHandles)
        assertFailsWith<WebViewUnsupportedException> { first.symbol("unvalidated_export") }
    }
    @Test fun distinctSuccessfulPathsCannotRetainUnboundedProcessLibraries() {
        val libraries = PinnedWebViewHelpers { FakeHelper() }
        repeat(8) { libraries.load("/sdk/$it", "libnativekit_webview.so", false) }
        assertEquals(8, libraries.retainedHandles)
        assertFailsWith<WebViewUnsupportedException> { libraries.load("/sdk/ninth", "libnativekit_webview.so", false) }
        assertEquals(8, libraries.retainedHandles)
    }
}
