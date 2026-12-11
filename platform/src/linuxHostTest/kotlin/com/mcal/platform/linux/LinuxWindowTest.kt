@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.linux

import com.mcal.ui.*
import com.mcal.ui.runtime.*
import com.mcal.ui.layout.Arrangement
import com.mcal.ui.unit.dp

import com.mcal.input.*
import com.mcal.platform.desktop.*
import com.mcal.platform.*
import com.mcal.platform.sdl.*
import com.mcal.rhi.WgpuBackend
import com.mcal.rhi.WgpuResourceLimitException
import com.mcal.ui.Modifier
import com.mcal.ui.platform.testTag
import com.mcal.ui.runtime.mutableStateOf
import com.mcal.ui.runtime.UiHostFrameObservation
import com.mcal.ui.runtime.UiHostFrameObserver
import com.mcal.ui.runtime.UiScene
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import platform.posix.*
import kotlin.test.*

private fun options(backend: WgpuBackend = WgpuBackend.Auto): LinuxWindowOptions {
    val assets = checkNotNull(getenv("NATIVEKIT_LINUX_TEST_ASSETS")) { "Missing SDK Linux host test resources" }.toKString()
    return LinuxWindowOptions("NativeKit isolated host test", 480, 360, backend, software = true,
        resourcesDirectory = assets, runtimePath = "$assets/lib/libnativekit_runtime.so")
}
private fun send(host: DesktopWindowHost, fill: nk_sdl_event.() -> Unit) = memScoped {
    val event = alloc<nk_sdl_event>(); event.fill(); check(host.sdl.push(event.ptr) == 1)
}

class LinuxWindowTest {
    @Test fun nativeViewportRetainsDrawableDimensionsInsteadOfCanvasDownsampling() {
        assertEquals(Triple(7680, 4320, 2f), desktopViewport(3840, 7680, 4320, 8192))
        assertEquals(Triple(0, 0, 1f), desktopViewport(0, 0, 0, 8192))
        assertFailsWith<WgpuResourceLimitException> { desktopViewport(8192, 16384, 8192, 8192) }
    }
    @Test fun windowRendersRoutesInputResizesAndAwaitsOwnerFinalizers() {
        lateinit var host: DesktopWindowHost
        var creates = 0; var closes = 0; var finalizer = false
        val count = mutableStateOf(0); val text = mutableStateOf("")
        val events = mutableListOf<InputEvent>()
        lateinit var closingWindow: ApplicationWindow
        val application = object : NativeKitApplication {
            override val identity=com.mcal.platform.ApplicationIdentity("com.nativekit.platform.test","fixtures")
            override fun create(window: ApplicationWindow) {
        kotlin.test.assertNotNull(window.scope.coroutineContext[com.mcal.image.ui.ImageUiOwner])
                closingWindow = window
                creates++
                val owner = pthread_self()
                window.input.listen { events += it; false }
                window.setContent {
                    Column(Modifier.fillMaxSize().padding(16f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("NativeKit · Привет")
                        Text("Count: ${count.value}")
                        Button({ count.value++ }, Modifier.width(220f).height(48f).testTag("increase")) { Text("Increase") }
                        TextField(text.value, { text.value = it }, Modifier.width(300f).height(60f).testTag("field"))
                    }
                }
                window.scope.launch {
                    try { awaitCancellation() }
                    finally { withContext(NonCancellable) { delay(25); assertEquals(owner, pthread_self()); finalizer = true } }
                }
                window.scope.launch {
                    delay(100)
                    assertTrue(host.readPixels().toSet().size > 20, "The window must contain rendered text/widgets")
                    val worker = withContext(Dispatchers.Default) { pthread_self() }
                    assertNotEquals(owner, worker); assertEquals(owner, pthread_self())
                    host.sdl.focusWindow(checkNotNull(host.nativeWindow)); delay(100)
                    val button = checkNotNull(window.scene.bounds("increase"))
                    for (type in listOf(0x401u, 0x402u)) send(host) {
                        this.type = type; this.button.windowID = host.sdl.windowId(checkNotNull(host.nativeWindow))
                        this.button.which = 0u; this.button.button = 1u
                        this.button.x = (button.x + 20).toInt(); this.button.y = (button.y + 20).toInt()
                    }
                    delay(100); assertEquals(1, count.value)
                    window.scene.focus("field")
                    send(host) {
                        type = 0x303u; this.text.windowID = host.sdl.windowId(checkNotNull(host.nativeWindow))
                        val bytes = "Привет🦀".encodeToByteArray()
                        bytes.forEachIndexed { index, byte -> this.text.text[index] = byte }
                        this.text.text[bytes.size] = 0
                    }
                    delay(100); assertEquals("Привет🦀", text.value)
                    host.sdl.resize(checkNotNull(host.nativeWindow), 620, 420)
                    delay(100)
                    assertTrue(host.pixelSize.first >= 620); assertTrue(host.pixelSize.second >= 420)
                    assertEquals(1, count.value); assertEquals("Привет🦀", text.value)
                    // Closing occurs while a cancellable child still owns a suspending finalizer.
                    window.close()
                }
            }
            override fun closed() {
                assertTrue(finalizer)
                closingWindow.close(); closingWindow.close()
                closes++
            }
        }
        host = DesktopWindowHost(application, options().desktop()); host.run()
        assertEquals(1, creates); assertEquals(1, closes); assertTrue(finalizer)
        assertTrue(events.filterIsInstance<InputEvent.Text>().any { it.text == "Привет🦀" })
    }

    @Test fun actualSdlLoopObservesPrepareDrawAndIdleWithoutDrivingExtraFrames() {
        data class Frame(
            val callbacks: List<String>, val compositions: Long, val subtrees: Long,
            val layouts: Long, val draws: Long, val preparedLayouts: Long,
            val drawsBeforeDraw: Long, val drawsInsideDraw: Long,
        )
        lateinit var host: DesktopWindowHost
        val label = mutableStateOf("initial host frame")
        val frames = mutableListOf<Frame>()
        val observerFailures = mutableListOf<Throwable>()
        var handle: AutoCloseable? = null
        var begins = 0; var finished = 0; var aborted = 0; var detached = 0; var closes = 0
        var verified = false
        val application = object : NativeKitApplication {
            override val identity = ApplicationIdentity("com.nativekit.platform.test", "fixtures")
            override fun create(window: ApplicationWindow) {
                assertNotNull(host.nativeWindow)
                assertTrue(host.pixelSize.first > 0 && host.pixelSize.second > 0)
                val ownerThread = pthread_self()
                window.setContent {
                    Column(Modifier.fillMaxSize().padding(16f)) {
                        Text("Actual Linux SDL host observation")
                        Text(label.value)
                    }
                }
                handle = window.scene.observeHostFrames(object : UiHostFrameObserver {
                    override fun beginFrame(scene: UiScene): UiHostFrameObservation {
                        assertSame(window.scene, scene); assertEquals(ownerThread, pthread_self())
                        begins++
                        val calls = mutableListOf("begin")
                        val compositions = scene.compositionCount; val subtrees = scene.subtreeCompositionCount
                        val layouts = scene.layoutCount; val draws = scene.drawCount
                        var preparedLayouts = 0L; var drawsBeforeDraw = 0L; var drawStart = 0L; var drawsInsideDraw = 0L
                        var completed = false
                        // Observe only: these callbacks never prepare, draw, pump, or request a frame.
                        return object : UiHostFrameObservation {
                            override fun onPrepareStart() { assertEquals(ownerThread, pthread_self()); calls.add("prepareStart") }
                            override fun onPrepareEnd() { calls.add("prepareEnd"); preparedLayouts = scene.layoutCount - layouts }
                            override fun onDrawStart() {
                                calls.add("drawStart"); drawsBeforeDraw = scene.drawCount - draws; drawStart = scene.drawCount
                            }
                            override fun onDrawEnd() { calls.add("drawEnd"); drawsInsideDraw = scene.drawCount - drawStart }
                            override fun onFrameFinished() { calls.add("finished"); completed = true; finished++ }
                            override fun close() {
                                calls.add("close"); assertEquals(ownerThread, pthread_self())
                                if (!completed) { aborted++; return }
                                check(frames.size < 512) { "Observed host frame bound exceeded" }
                                frames.add(Frame(calls.toList(), scene.compositionCount - compositions,
                                    scene.subtreeCompositionCount - subtrees, scene.layoutCount - layouts,
                                    scene.drawCount - draws, preparedLayouts, drawsBeforeDraw, drawsInsideDraw))
                            }
                        }
                    }
                    override fun onDetached(scene: UiScene) { assertEquals(ownerThread, pthread_self()); detached++ }
                }, onFailure = { observerFailures.add(it); window.close() })
                window.scope.launch {
                    try {
                        suspend fun awaitFrame(after: Int = 0, predicate: (Frame) -> Boolean): Frame = withTimeout(5000) {
                            var match = frames.drop(after).firstOrNull(predicate)
                            while (match == null) {
                                delay(20) // Let the real owner dispatcher and SDL rendering loop progress.
                                match = frames.drop(after).firstOrNull(predicate)
                            }
                            checkNotNull(match)
                        }
                        val initial = awaitFrame { it.compositions + it.subtrees > 0 && it.draws == 1L }
                        assertEquals(1L, initial.layouts)
                        val beforeChange = frames.size
                        label.value = "changed by UI owner"
                        val changed = awaitFrame(beforeChange) { it.compositions + it.subtrees > 0 && it.draws == 1L }
                        assertEquals(1L, changed.layouts)
                        val afterChange = frames.size
                        val idle = awaitFrame(afterChange) { it.draws == 0L && it.layouts == 0L && it.compositions == 0L && it.subtrees == 0L }
                        assertEquals(listOf("begin", "prepareStart", "prepareEnd", "finished", "close"), idle.callbacks)
                        verified = true
                    } finally { window.close() }
                }
            }
            override fun closed() { closes++ }
        }
        host = DesktopWindowHost(application, options().desktop())
        try { host.run() } finally { handle?.close() }
        assertTrue(observerFailures.isEmpty(), observerFailures.toString())
        assertTrue(verified, "The normal SDL loop must observe initial, changed, and idle host frames")
        assertEquals(1, closes); assertEquals(1, detached); assertEquals(0, aborted)
        assertEquals(begins, finished); assertEquals(finished, frames.size)
        for (frame in frames) {
            val expected = if (frame.draws == 1L)
                listOf("begin", "prepareStart", "prepareEnd", "drawStart", "drawEnd", "finished", "close")
            else listOf("begin", "prepareStart", "prepareEnd", "finished", "close")
            assertEquals(expected, frame.callbacks)
            assertTrue(frame.draws in 0L..1L)
            assertEquals(0L, frame.drawsBeforeDraw)
            assertEquals(frame.draws, frame.drawsInsideDraw)
            assertEquals(frame.layouts, frame.preparedLayouts)
        }
        // Finished establishes synchronous host presentation returned, not GPU completion.
    }

    @Test fun explicitOpenGlAndStartupFailureReleaseTheirWindowAndDispatcher() {
        val broken = options().copy(resourcesDirectory = "/missing-nativekit-test-resources")
        assertFailsWith<IllegalStateException> { NativeKitLinux.run(object : NativeKitApplication {
            override val identity=com.mcal.platform.ApplicationIdentity("com.nativekit.platform.test","fixtures")
            override fun create(window: ApplicationWindow) {
                kotlin.test.assertNotNull(window.scope.coroutineContext[com.mcal.image.ui.ImageUiOwner])
                fail("Startup must fail before application.create")
            }
        }, broken) }
        var closed = false
        NativeKitLinux.run(object : NativeKitApplication {
            override val identity=com.mcal.platform.ApplicationIdentity("com.nativekit.platform.test","fixtures")
            override fun create(window: ApplicationWindow) {
        kotlin.test.assertNotNull(window.scope.coroutineContext[com.mcal.image.ui.ImageUiOwner])
                window.setContent { Text("OpenGL native host") }
                window.scope.launch { delay(100); window.close() }
            }
            override fun closed() { closed = true }
        }, options(WgpuBackend.OpenGL))
        assertTrue(closed)
    }

    @Test fun preeditOffsetsPreserveUtf16Surrogates() {
        assertEquals(3, utf16Offset("A🦀Б", 2))
        assertEquals(4, utf16Offset("A🦀Б", 50))
        assertEquals(0, utf16Offset("A🦀Б", -1))
    }

    @Test fun gtkKeyValuesAndModifiersAreNormalized() {
        assertEquals(Key.A, gtkKey('A'.code)); assertEquals(Key.Z, gtkKey('z'.code))
        assertEquals(Key.Digit5, gtkKey('5'.code)); assertEquals(Key.Enter, gtkKey(0xff8d))
        assertEquals(Key.Left, gtkKey(0xff51)); assertEquals(Key.F12, gtkKey(0xffc9))
        assertEquals(Key.Unknown, gtkKey(0x1008ff12))
        assertEquals(Modifiers(shift = true, control = true, alt = true, meta = true), gtkModifiers(1u or 2u or 4u or 8u))
    }

    @Test fun portalUrisDecodeUtf8AndRejectRemoteOrMalformedPaths() {
        assertEquals("/tmp/hello 🦀.txt", portalFilePath("file:///tmp/hello%20%F0%9F%A6%80.txt"))
        assertEquals("/tmp/a+b", portalFilePath("file://localhost/tmp/a+b"))
        assertFailsWith<IllegalArgumentException> { portalFilePath("file://remote/tmp/file") }
        assertFailsWith<IllegalArgumentException> { portalFilePath("file:///tmp/%00") }
        assertFailsWith<IllegalArgumentException> { portalFilePath("file:///tmp/%FF") }
        assertFailsWith<IllegalArgumentException> { portalFilePath("file:///tmp/%2") }
    }

    @Test fun droppedFileKeepsItsOpenSourceAfterPathIsRemoved() {
        val path = memScoped {
            val name = "/tmp/nativekit-drop-XXXXXX".cstr.getPointer(this)
            val fd = mkstemp(name); check(fd >= 0)
            try {
                val data = "hello".encodeToByteArray()
                data.usePinned { check(write(fd, it.addressOf(0), data.size.convert()).toInt() == data.size) }
            } finally { close(fd) }
            name.toKString()
        }
        lateinit var host: DesktopWindowHost
        var checked = false
        try {
            val application = object : NativeKitApplication {
                override val identity=com.mcal.platform.ApplicationIdentity("com.nativekit.platform.test","fixtures")
                override fun create(window: ApplicationWindow) {
        kotlin.test.assertNotNull(window.scope.coroutineContext[com.mcal.image.ui.ImageUiOwner])
                    val services = DesktopServices(host.sdl, window.scope, checkNotNull(host.nativeWindow))
                    window.scope.launch {
                        try {
                            services.drop(path)
                            val file = withTimeout(5000) { services.droppedFiles.first() }
                            unlink(path)
                            val bytes = ByteArray(5)
                            assertEquals(5, file.readAt(0, bytes)); assertEquals("hello", bytes.decodeToString())
                            file.closeAndJoin(); checked = true
                        } finally { services.close(); window.close() }
                    }
                }
            }
            host = DesktopWindowHost(application, options().desktop()); host.run()
            assertTrue(checked)
        } finally { unlink(path) }
    }
}
