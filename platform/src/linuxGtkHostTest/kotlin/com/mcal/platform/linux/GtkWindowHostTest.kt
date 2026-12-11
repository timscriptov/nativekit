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
        assertEquals("1", getenv("NATIVEKIT_LINUX_GTK_TEST_ENABLED")?.toKString())
        val backend = assertNotNull(getenv("NATIVEKIT_LINUX_GTK_TEST_BACKEND")).toKString()
        assertTrue(backend == "x11" || backend == "wayland", "GTK test backend must be an explicit supported single backend")
        assertEquals(backend, getenv("GDK_BACKEND")?.toKString())
        if (backend == "wayland") {
            assertFalse(getenv("WAYLAND_DISPLAY")?.toKString().isNullOrBlank())
            val runtimeDirectory = assertNotNull(getenv("XDG_RUNTIME_DIR")).toKString()
            assertTrue(runtimeDirectory.startsWith("/") && runtimeDirectory.isNotBlank())
            assertNull(getenv("DISPLAY"), "The actual Wayland test process must have no X11 fallback display")
        }
        val assets = assertNotNull(getenv("NATIVEKIT_LINUX_TEST_ASSETS")).toKString()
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
                assertTrue(page.capabilities.evaluateScripts); assertTrue(page.capabilities.privateBrowsing)
                window.setContent { GtkPublicContent(label.value, page) }
                handle = window.scene.observeHostFrames(object : UiHostFrameObserver {
                    override fun beginFrame(scene: UiScene): UiHostFrameObservation {
                        assertSame(window.scene, scene); assertEquals(ownerThread, pthread_self())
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
                                assertEquals(ownerThread, pthread_self())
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
                    override fun onDetached(scene: UiScene) { assertEquals(ownerThread, pthread_self()); detached++ }
                }, onFailure = { observerFailures.add(it); window.close() })
                window.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() }
                    finally { withContext(NonCancellable) {
                        delay(25); assertEquals(ownerThread, pthread_self()); finalizerJoined = true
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
                        assertEquals(1L, initial.layouts)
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
                        assertEquals(ownerThread, pthread_self())
                        val beforeChange = frames.size; label.value = "changed by GTK owner"
                        val changed = awaitFrame(beforeChange) { it.compositions > 0 && it.draws == 1L }
                        assertEquals(1L, changed.layouts)
                        val afterChange = frames.size
                        awaitFrame(afterChange) { it.compositions == 0L && it.layouts == 0L && it.draws == 0L }
                        checked = true
                    } finally { window.close() }
                }
            }
            override fun closed() {
                assertTrue(finalizerJoined, "GTK must await a suspending owner finalizer before application.closed")
                assertEquals(LifecycleState.Destroyed, retainedWindow.lifecycle.state.value)
                assertTrue(assertNotNull(view).state.value.closed, "Window-owned native WebView must close before its parent")
                closes++
            }
        }
        try {
            NativeKitLinux.run(application, LinuxWindowOptions("NativeKit isolated GTK host test", 480, 360,
                backend = WgpuBackend.Auto, software = true, resourcesDirectory = assets,
                runtimePath = "$assets/lib/libnativekit_runtime.so", hostBackend = LinuxHostBackend.GTK))
        } finally { handle?.close() }
        assertTrue(observerFailures.isEmpty(), observerFailures.toString())
        assertTrue(checked); assertTrue(observedStarted); assertTrue(finalizerJoined)
        assertEquals(1, creates); assertEquals(1, closes); assertEquals(1, detached); assertEquals(0, aborted)
        assertTrue(frames.isNotEmpty())
        for (frame in frames) {
            val expected = if (frame.draws == 1L)
                listOf("begin", "prepareStart", "prepareEnd", "drawStart", "drawEnd", "finished", "close")
            else listOf("begin", "prepareStart", "prepareEnd", "finished", "close")
            assertEquals(expected, frame.callbacks)
            assertTrue(frame.draws in 0L..1L)
        }
        assertFailsWith<IllegalStateException> { assertNotNull(view).loadHtml("late closed view") }
        // Finished means synchronous host presentation returned, not asynchronous GPU completion.
    }
}
