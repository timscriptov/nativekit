package com.mcal.webview

import kotlin.test.*

class WebViewHelperPathsTest {
    @Test fun sdkRuntimeDirectoryPrecedesOsBasename() {
        assertEquals(listOf("/opt/sdk/lib/libnativekit_webview.so", "libnativekit_webview.so"), webViewHelperCandidates("/opt/sdk/lib/", "libnativekit_webview.so"))
        assertEquals(listOf("C:/app/native/nativekit_webview.dll", "nativekit_webview.dll"), webViewHelperCandidates("C:\\app\\native", "nativekit_webview.dll"))
    }
    @Test fun explicitFileAndOsDefaultRemainBounded() {
        assertEquals(listOf("/app/custom.so.1", "libnativekit_webview.so"), webViewHelperCandidates("/app/custom.so.1", "libnativekit_webview.so"))
        assertEquals(listOf("nativekit_webview.dll"), webViewHelperCandidates(null, "nativekit_webview.dll"))
        assertEquals(listOf("nativekit_webview.dll"), webViewHelperCandidates("nativekit_webview.dll", "nativekit_webview.dll"))
    }
    @Test fun invalidHostHintsFailBeforeLoadingAnything() {
        for (hint in listOf("", " ", "x\u0000y", "x".repeat(4097))) assertFailsWith<WebViewUnsupportedException> { webViewHelperCandidates(hint, "libnativekit_webview.so") }
    }
}
