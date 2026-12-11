@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.platform.browser

import com.mcal.ui.*
import com.mcal.ui.runtime.*
import com.mcal.ui.layout.Arrangement
import com.mcal.ui.unit.dp

import com.mcal.capture.*
import com.mcal.platform.*
import com.mcal.ui.Modifier
import com.mcal.ui.platform.testTag
import com.mcal.ui.runtime.mutableStateOf
import com.mcal.ui.widget.UiImage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.runTest
import kotlin.js.*
import kotlin.test.*

private fun cameraMount(): String = js("""{
    const root=document.createElement('div');root.id='nativekit-camera-window-'+crypto.randomUUID();
    root.style.cssText='position:fixed;left:0;top:0;width:390px;height:640px';document.body.appendChild(root);return root.id;
}""")
private fun removeCameraMount(id: String): Unit = js("{document.getElementById(id)?.remove();}")

/** Common application code: no browser capture factory, pixel provider or permission adapter. */
private class CameraApplication : NativeKitApplication {
    override val identity=com.mcal.platform.ApplicationIdentity("com.nativekit.platform.test","fixtures")
    val first = CompletableDeferred<VideoFrame>()
    val frame = mutableStateOf<VideoFrame?>(null)
    var session: CaptureSession? = null
    var closed = false
    override fun create(window: ApplicationWindow) {
        window.scope.launch {
            val capture = window.capture.bindToLifecycle(window.scope, window.lifecycle,
                CaptureConfiguration(setOf(CaptureUseCase.Preview, CaptureUseCase.ImageCapture)))
            session = capture
            capture.frames.collect {
                frame.value = it
                if (it != null) first.complete(it)
            }
        }
        window.setContent {
            Column(Modifier.fillMaxSize().padding(20f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("NativeKit camera")
                frame.value?.let {
                    Image(UiImage(checkNotNull(it.resource), it.width, it.height), "Camera",
                        Modifier.width(240f).height(180f).testTag("camera"))
                }
            }
        }
    }
    override fun closed() { frame.value = null; first.cancel(); closed = true }
}

class BrowserCaptureWindowTest {
    @Test fun windowSuppliesCapturePixelsAndWaitsForDeviceShutdown() = runTest {
        verifyBrowserHostSourceAssets()
        withContext(Dispatchers.Default) {
            val mount = cameraMount()
            val app = CameraApplication()
            val errors = mutableListOf<Throwable>()
            var running: BrowserApplication? = null
            try {
                val host = NativeKitBrowser.open(app, BrowserWindowOptions(mount, onError = errors::add))
                running = host
                assertTrue(host.window.capture.capabilities.photo)
                val frame = withTimeout(15_000) { app.first.await() }
                val resource = checkNotNull(frame.resource)
                val pixels = assertNotNull(host.window.resolveImage(resource))
                assertEquals(frame.width, pixels.width); assertEquals(frame.height, pixels.height)
                val snapshot = host.readSnapshot()
                assertNotNull(host.window.scene.bounds("camera"))
                assertTrue(snapshot.pixels.toSet().size > 10)
                host.close(); host.awaitClosed()
                assertTrue(app.closed)
                assertEquals(CapturePhase.Closed, app.session?.state?.value?.phase)
                assertNull(host.window.resolveImage(resource))
                assertTrue(errors.isEmpty(), errors.joinToString { it.message.orEmpty() })
            } finally {
                withContext(NonCancellable) {
                    running?.close()
                    try { running?.awaitClosed() } finally { removeCameraMount(mount) }
                }
            }
        }
    }
}
