@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.linux

import com.mcal.lifecycle.LifecycleState
import com.mcal.platform.*
import com.mcal.rhi.WgpuBackend
import com.mcal.ui.Column
import com.mcal.ui.Modifier
import com.mcal.ui.Text
import com.mcal.ui.layout.Arrangement
import com.mcal.ui.runtime.Composable
import com.mcal.ui.runtime.UiHostFrameObservation
import com.mcal.ui.runtime.UiHostFrameObserver
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.runtime.mutableStateOf
import com.mcal.ui.unit.dp
import com.mcal.webview.WebView
import com.mcal.webview.WebViewOptions
import kotlinx.cinterop.toKString
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import platform.posix.getenv
import platform.posix.pthread_self
import kotlin.test.*

@Composable
private fun GtkPublicContent(label: String, page: WebView) {
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Public GTK Kotlin host")
        Text(label)
        WebView(view = page, modifier = Modifier.width(380.dp).height(160.dp))
    }
}

/** Actual public Kotlin GTK host; requires the fresh hash-verified Root and GTK/WebKit helper. */
class GtkWindowHostTest {
    private data class Frame(val callbacks: List<String>, val compositions: Long, val layouts: Long, val draws: Long)

    @Test fun publicGtkWindowRendersObservesFramesLoadsWebViewAndJoinsFinalizers() {
        assertEquals("1", getenv("NATIVEKIT_LINUX_GTK_TEST_ENABLED")?.toKString(), "The explicit GTK host test gate must be enabled")
        val backend = assertNotNull(getenv("NATIVEKIT_LINUX_GTK_TEST_BACKEND"), "The selected GTK test backend must be supplied").toKString()
        assertTrue(backend == "x11" || backend == "wayland", "GTK test backend must be an explicit supported single backend")
        assertEquals(backend, getenv("GDK_BACKEND")?.toKString(), "GDK must use exactly the selected GTK test backend")
        if (backend == "wayland") {
            assertFalse(getenv("WAYLAND_DISPLAY")?.toKString().isNullOrBlank(), "Wayland requires an explicit compositor socket name")
            val runtimeDirectory = assertNotNull(getenv("XDG_RUNTIME_DIR"), "Wayland requires the owned compositor runtime directory").toKString()
            assertTrue(runtimeDirectory.startsWith("/") && runtimeDirectory.isNotBlank(), "The Wayland runtime directory must be a nonblank absolute path")
            assertNull(getenv("DISPLAY"), "The actual Wayland test process must have no X11 fallback display")
        }
        val assets = assertNotNull(getenv("NATIVEKIT_LINUX_TEST_ASSETS"), "Fresh GTK host runtime assets must be supplied").toKString()
        val label = mutableStateOf("initial GTK frame")
        val frames = mutableListOf<Frame>()
        val observerFailures = mutableListOf<Throwable>()
        var handle: AutoCloseable? = null
        var view: WebView? = null
        var creates = 0; var closes = 0; var detached = 0; var aborted = 0
        var finalizerJoined = false; var checked = false; var observedStarted = false
        lateinit var retainedWindow: ApplicationWindow
        val application = object : NativeKitApplication {
            override val identity = ApplicationIdentity("com.nativekit.platform.test", "gtk-fixtures")
            override fun create(window: ApplicationWindow) {
                creates++; retainedWindow = window
                val ownerThread = pthread_self()
                assertTrue(window.webViews.available, "Explicit GTK must install a real system WebView owner")
                val page = window.webViews.create(WebViewOptions(privateBrowsing = true)); view = page
                assertTrue(page.capabilities.evaluateScripts, "The GTK WebView must expose real script evaluation")
                assertTrue(page.capabilities.privateBrowsing, "The GTK WebView must support the requested private browsing mode")
                window.setContent { GtkPublicContent(label.value, page) }
                handle = window.scene.observeHostFrames(object : UiHostFrameObserver {
                    override fun beginFrame(scene: UiScene): UiHostFrameObservation {
                        assertSame(window.scene, scene, "Host frame observation must receive this window scene")
                        assertEquals(ownerThread, pthread_self(), "Host frame begin must execute on the GTK UI owner thread")
                        val calls = mutableListOf("begin")
                        val composition = scene.compositionCount + scene.subtreeCompositionCount
                        val layout = scene.layoutCount; val draw = scene.drawCount
                        var finished = false
                        return object : UiHostFrameObservation {
                            override fun onPrepareStart() { calls.add("prepareStart") }
                            override fun onPrepareEnd() { calls.add("prepareEnd") }
                            override fun onDrawStart() { calls.add("drawStart") }
                            override fun onDrawEnd() { calls.add("drawEnd") }
                            override fun onFrameFinished() {
                                calls.add("finished"); finished = true
                                assertEquals(ownerThread, pthread_self(), "Host frame finish must execute on the GTK UI owner thread")
                                observedStarted = observedStarted || window.lifecycle.state.value == LifecycleState.Started || window.lifecycle.state.value == LifecycleState.Resumed
                            }
                            override fun close() {
                                calls.add("close")
                                if (!finished) { aborted++; return }
                                check(frames.size < 8192) { "GTK host observation bound exceeded" }
                                frames.add(Frame(calls.toList(), scene.compositionCount + scene.subtreeCompositionCount - composition,
                                    scene.layoutCount - layout, scene.drawCount - draw))
                            }
                        }
                    }
                    override fun onDetached(scene: UiScene) { assertEquals(ownerThread, pthread_self(), "Host observer detach must execute on the GTK UI owner thread"); detached++ }
                }, onFailure = { observerFailures.add(it); window.close() })
                window.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() }
                    finally { withContext(NonCancellable) {
                        delay(25); assertEquals(ownerThread, pthread_self(), "The suspending window finalizer must resume on the GTK UI owner thread"); finalizerJoined = true
                    } }
                }
                window.scope.launch {
                    try {
                        suspend fun awaitFrame(after: Int = 0, predicate: (Frame) -> Boolean): Frame = withTimeout(10_000) {
                            var match = frames.drop(after).firstOrNull(predicate)
                            while (match == null) { delay(20); match = frames.drop(after).firstOrNull(predicate) }
                            checkNotNull(match)
                        }
                        val initial = awaitFrame { it.compositions > 0 && it.draws == 1L }
                        assertEquals(1L, initial.layouts, "The first composed/drawn GTK frame must perform exactly one layout")
                        val placement = window.scene.diagnosticTree().nodes.singleOrNull { it.key.contains(":native:") }
                        val bounds = assertNotNull(placement, "The composed native WebView placement must exist").bounds
                        assertTrue(bounds.width > 0 && bounds.height > 0, "The SDK WebView widget must be placed in the GTK window")
                        page.loadHtml("""<!doctype html><meta charset="utf-8">
                            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-eval'">
                            <title>NativeKit GTK public host</title><p id="probe" data-value="21">loaded through SDK widget</p>""")
                        withTimeout(15_000) {
                            page.state.first {
                                assertNull(it.error, "Local GTK WebView document must load without a backend error")
                                !it.loading && it.title == "NativeKit GTK public host"
                            }
                        }
                        val result = withTimeout(5000) { page.evaluateJavaScript(
                            "document.title === 'NativeKit GTK public host' && document.getElementById('probe').textContent === 'loaded through SDK widget' ? Number(document.getElementById('probe').dataset.value) * 2 : -1") }
                        assertEquals("42", result, "The real WebKit document must be evaluated through the public SDK view")
                        assertEquals(ownerThread, pthread_self(), "Public WebView evaluation must resume on the GTK UI owner thread")
                        val beforeChange = frames.size; label.value = "changed by GTK owner"
                        val changed = awaitFrame(beforeChange) { it.compositions > 0 && it.draws == 1L }
                        assertEquals(1L, changed.layouts, "The changed-label GTK frame must perform exactly one layout")
                        val afterChange = frames.size
                        awaitFrame(afterChange) { it.compositions == 0L && it.layouts == 0L && it.draws == 0L }
                        checked = true
                    } finally { window.close() }
                }
            }
            override fun closed() {
                assertTrue(finalizerJoined, "GTK must await a suspending owner finalizer before application.closed")
                assertEquals(LifecycleState.Destroyed, retainedWindow.lifecycle.state.value, "The GTK window lifecycle must be destroyed before application.closed")
                assertTrue(assertNotNull(view, "The GTK window must have created its WebView before closing").state.value.closed, "Window-owned native WebView must close before its parent")
                closes++
            }
        }
        try {
            NativeKitLinux.run(application, LinuxWindowOptions("NativeKit isolated GTK host test", 480, 360,
                backend = WgpuBackend.Auto, software = true, resourcesDirectory = assets,
                runtimePath = "$assets/lib/libnativekit_runtime.so", hostBackend = LinuxHostBackend.GTK))
        } finally { handle?.close() }
        assertTrue(observerFailures.isEmpty(), "GTK host frame observers must complete without callback failure: $observerFailures")
        assertTrue(checked, "The $backend GTK host must finish render, WebView load/evaluation, state-change and idle-frame checks; completed frames=${frames.size}")
        assertTrue(observedStarted, "A completed $backend GTK host frame must observe a Started or Resumed window lifecycle; completed frames=${frames.size}")
        assertTrue(finalizerJoined, "The $backend GTK run must join the suspending owner finalizer before returning")
        assertEquals(1, creates, "The GTK application must create exactly one window")
        assertEquals(1, closes, "The GTK application must report exactly one completed close")
        assertEquals(1, detached, "Scene teardown must detach its frame observer exactly once")
        assertEquals(0, aborted, "Normal GTK window teardown must leave no aborted host frame observations")
        assertTrue(frames.isNotEmpty(), "The real $backend GTK window must complete at least one observed host frame")
        for (frame in frames) {
            val expected = if (frame.draws == 1L)
                listOf("begin", "prepareStart", "prepareEnd", "drawStart", "drawEnd", "finished", "close")
            else listOf("begin", "prepareStart", "prepareEnd", "finished", "close")
            assertEquals(expected, frame.callbacks, "GTK host callback ordering must match whether this frame drew; draws=${frame.draws}, compositions=${frame.compositions}, layouts=${frame.layouts}")
            assertTrue(frame.draws in 0L..1L, "Each GTK host frame must draw at most once; actual draws=${frame.draws}")
        }
        assertFailsWith<IllegalStateException>("A disposed GTK WebView must reject late public loads") { assertNotNull(view, "A retained GTK WebView must exist for the closed-view assertion").loadHtml("late closed view") }
        // Finished means synchronous host presentation returned, not asynchronous GPU completion.
    }
}
