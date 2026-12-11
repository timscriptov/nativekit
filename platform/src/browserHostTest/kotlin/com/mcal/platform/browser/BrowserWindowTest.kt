@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.platform.browser

import com.mcal.ui.*
import com.mcal.ui.runtime.*
import com.mcal.ui.layout.Arrangement
import com.mcal.ui.unit.dp

import com.mcal.lifecycle.LifecycleState
import com.mcal.platform.*
import com.mcal.rhi.WgpuBackend
import com.mcal.ui.Modifier
import com.mcal.ui.platform.testTag
import com.mcal.ui.runtime.mutableStateOf
import com.mcal.ui.runtime.UiHostFrameObserver
import com.mcal.ui.runtime.UiHostFrameObservation
import com.mcal.ui.runtime.UiScene
import kotlinx.browser.document
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.js.*
import kotlin.test.*

private var mountSequence = 0
internal fun mount(): String = "nativekit-host-test-${++mountSequence}".also { id ->
    document.createElement("div").also {
        it.id = id; it.setAttribute("style", "position:fixed;left:0;top:0;width:390px;height:640px")
        document.body!!.appendChild(it)
    }
}
internal fun removeMount(id: String) { document.getElementById(id)?.let { it.parentNode?.removeChild(it) } }
private fun pause(): Promise<JsBoolean> = js("new Promise(resolve=>setTimeout(()=>resolve(true),20))")
private fun tap(id: String, x: Float, y: Float): Unit = js("""{
    const canvas=document.getElementById(id).querySelector('canvas'),r=canvas.getBoundingClientRect();
    for(const type of ['pointerdown','pointerup'])canvas.dispatchEvent(new PointerEvent(type,{bubbles:true,cancelable:true,pointerId:1,pointerType:'mouse',button:0,buttons:type==='pointerdown'?1:0,clientX:r.left+x,clientY:r.top+y}));
}""")
private fun activateFromKeyboard(id: String): Unit = js("""{
    const canvas=document.getElementById(id).querySelector('canvas'),previous=document.activeElement;
    for(const type of ['keydown','keyup'])previous.dispatchEvent(new KeyboardEvent(type,{bubbles:true,cancelable:true,code:'Tab',key:'Tab',shiftKey:true}));
    if(document.activeElement!==canvas)throw new Error('Closing a text field must restore keyboard input to the canvas');
    for(const type of ['keydown','keyup'])canvas.dispatchEvent(new KeyboardEvent(type,{bubbles:true,cancelable:true,code:'Space',key:' '}));
}""")
private fun edit(id: String, value: String, composing: Boolean): Unit = js("""{
    const area=document.getElementById(id).querySelector('textarea');
    if(composing)area.dispatchEvent(new CompositionEvent('compositionstart',{bubbles:true}));
    area.value=value;area.setSelectionRange(value.length,value.length);
    area.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'insertText',isComposing:composing}));
    if(composing)area.dispatchEvent(new CompositionEvent('compositionend',{bubbles:true,data:value}));
}""")
private external interface FontGate : JsAny { val started: Promise<JsBoolean>; val pending: Int; fun restore() }
private fun fontGate(): FontGate = js("""{
    const original=globalThis.fetch,waiting=new Set();let entered,restored=false;
    const started=new Promise(resolve=>entered=resolve);
    globalThis.fetch=function(input,options){
        if(!new URL(String(input),document.baseURI).pathname.startsWith('/fonts/'))return original.apply(this,arguments);
        entered(true);return new Promise((resolve,reject)=>{
            const abort=()=>{waiting.delete(abort);options.signal.removeEventListener('abort',abort);reject(new DOMException('Aborted','AbortError'));};
            waiting.add(abort);options.signal.addEventListener('abort',abort,{once:true});if(options.signal.aborted)abort();
        });
    };
    return {started,get pending(){return waiting.size;},restore(){if(!restored){restored=true;globalThis.fetch=original;for(const abort of [...waiting])abort();}}};
}""")
private fun nowMillis(): Double = js("performance.now()")
private fun canvasId(mount: String): String = js("document.getElementById(mount).querySelector('canvas').id")
private fun loseContext(mount: String): Unit = js("""{
    const canvas=document.getElementById(mount).querySelector('canvas');
    const extension=canvas.getContext('webgl2').getExtension('WEBGL_lose_context');
    if(!extension)throw new Error('WEBGL_lose_context is required for this recovery test');extension.loseContext();
}""")
private fun notifyContextLoss(mount: String): Unit = js("""{
    document.getElementById(mount).querySelector('canvas').dispatchEvent(new Event('webglcontextlost',{cancelable:true}));
}""")
private external interface ViewportFixture : JsAny { fun resize(); fun restore() }
private fun viewportFixture(): ViewportFixture = js("""{
    const descriptor=Object.getOwnPropertyDescriptor(window,'visualViewport'),view=new EventTarget();
    Object.assign(view,{width:390,height:640,offsetLeft:0,offsetTop:0});
    Object.defineProperty(window,'visualViewport',{configurable:true,value:view});
    return {resize(){Object.assign(view,{height:360,offsetTop:24});view.dispatchEvent(new Event('resize'));},
        restore(){if(descriptor)Object.defineProperty(window,'visualViewport',descriptor);else delete window.visualViewport;}};
}""")
internal external interface FocusFixture : JsAny { fun restore() }
// Synthetic key events do not activate an OS window. Keep actual DOM focus while modelling an active test window.
internal fun foregroundFixture(): FocusFixture = js("""{
    const descriptor=Object.getOwnPropertyDescriptor(document,'hasFocus'),simulated=!document.hasFocus();
    if(simulated)Object.defineProperty(document,'hasFocus',{configurable:true,value:()=>true});
    return {restore(){if(simulated){if(descriptor)Object.defineProperty(document,'hasFocus',descriptor);else delete document.hasFocus;}}};
}""")
// An inactive headless OS window suppresses native focus notifications even when DOM activeElement changes.
private fun notifyDomFocus(): Unit = js("{window.dispatchEvent(new FocusEvent('focus'));}")
private fun releaseDomFocus(): Unit = js("{document.activeElement?.blur();window.dispatchEvent(new FocusEvent('focus'));}")
private class Demo : NativeKitApplication {
    override val identity=com.mcal.platform.ApplicationIdentity("com.nativekit.platform.test","fixtures")
    val count = mutableStateOf(0)
    val text = mutableStateOf("")
    var stopped = false; var closes = 0; var creates = 0
    override fun create(window: ApplicationWindow) {
        kotlin.test.assertNotNull(window.scope.coroutineContext[com.mcal.image.ui.ImageUiOwner])
        creates++
        window.scope.launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { stopped = true } }
        window.setContent {
            Column(Modifier.fillMaxSize().padding(20f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("Привет · NativeKit")
                Text("Count: ${count.value}")
                Button({ count.value++ }, Modifier.width(220f).height(48f).testTag("increase")) { Text("Increase") }
                TextField(text.value, { text.value = it }, Modifier.width(300f).height(60f).testTag("field"))
            }
        }
    }
    override fun closed() { assertTrue(stopped); closes++ }
}
private external interface NoGpuFixture : JsAny { fun restore() }
private fun noGpuFixture(): NoGpuFixture = js("""{
    const prototype=HTMLCanvasElement.prototype,original=prototype.getContext;
    const descriptor=Object.getOwnPropertyDescriptor(navigator,'gpu');
    Object.defineProperty(navigator,'gpu',{configurable:true,value:undefined});
    prototype.getContext=function(kind,...args){if(kind==='webgl2'||kind==='webgl'||kind==='experimental-webgl'||kind==='webgpu')return null;return original.call(this,kind,...args);};
    return {restore(){prototype.getContext=original;if(descriptor)Object.defineProperty(navigator,'gpu',descriptor);else delete navigator.gpu;}};
}""")

class BrowserWindowTest {
    @Test fun observedHostFrameFollowsPrepareDrawAndPresent() = runTest {
        verifyBrowserHostSourceAssets()
        val foreground = foregroundFixture(); val mount = mount(); val application = Demo()
        val running = NativeKitBrowser.open(application, BrowserWindowOptions(mount))
        val frames = mutableListOf<MutableList<String>>()
        val failures = mutableListOf<Throwable>()
        val layoutDeltas = mutableListOf<Long>(); val drawDeltas = mutableListOf<Long>()
        val observer = running.window.scene.observeHostFrames(object : UiHostFrameObserver {
            override fun beginFrame(scene: UiScene): UiHostFrameObservation {
                assertSame(running.window.scene, scene)
                val events = mutableListOf<String>(); frames += events
                var layoutBefore = 0L; var drawBefore = 0L
                return object : UiHostFrameObservation {
                    override fun onPrepareStart() { layoutBefore = scene.layoutCount; events += "prepareStart" }
                    override fun onPrepareEnd() { layoutDeltas += scene.layoutCount - layoutBefore; events += "prepareEnd" }
                    override fun onDrawStart() { drawBefore = scene.drawCount; events += "drawStart" }
                    override fun onDrawEnd() { drawDeltas += scene.drawCount - drawBefore; events += "drawEnd" }
                    override fun onFrameFinished() { events += "finished" }
                    override fun close() { events += "closed" }
                }
            }
        }, failures::add)
        try {
            val button = assertNotNull(running.window.scene.bounds("increase"))
            tap(mount, button.x + 20f, button.y + 20f)
            val expected = listOf("prepareStart", "prepareEnd", "drawStart", "drawEnd", "finished", "closed")
            val deadline = nowMillis() + 10_000
            while (frames.none { it == expected }) {
                assertTrue(nowMillis() < deadline, "No complete observed host frame: $frames")
                pause().await()
            }
            assertEquals(1, application.count.value)
            assertTrue(failures.isEmpty(), failures.toString())
            assertTrue(layoutDeltas.all { it in 0L..1L }, layoutDeltas.toString())
            assertTrue(drawDeltas.isNotEmpty() && drawDeltas.all { it == 1L }, drawDeltas.toString())
        } finally {
            observer.close(); running.close(); running.awaitClosed(); removeMount(mount); foreground.restore()
        }
    }

    @Test fun noGpuStillRendersTextAcceptsInputAndResizes() = runTest {
        verifyBrowserHostSourceAssets()
        val unavailable=noGpuFixture();val foreground=foregroundFixture();val mount=mount()
        val app=Demo();val errors=mutableListOf<Throwable>();var running:BrowserApplication?=null
        try {
            val host=NativeKitBrowser.open(app,BrowserWindowOptions(mount,onError=errors::add));running=host
            assertEquals(WgpuBackend.Canvas2D,host.capabilities.backend);assertNull(host.capabilities.hardwareAccelerated)
            val first=host.readSnapshot();assertTrue(first.pixels.toSet().size>10,"Real fonts/widgets must render without a GPU")
            val button=assertNotNull(host.window.scene.bounds("increase"));tap(mount,button.x+20,button.y+20)
            assertEquals(1,app.count.value);host.readSnapshot()
            val field=assertNotNull(host.window.scene.bounds("field"));tap(mount,field.x+20,field.y+20)
            edit(mount,"Без GPU · Кириллица 😀",false);assertEquals("Без GPU · Кириллица 😀",app.text.value)
            host.readSnapshot();tap(mount,button.x+20,button.y+20);assertEquals(2,app.count.value)
            document.getElementById(mount)!!.setAttribute("style","position:fixed;left:0;top:0;width:500px;height:420px")
            pause().await();val resized=host.readSnapshot();assertTrue(resized.width>first.width&&resized.height<first.height)
            assertEquals(1,app.creates);assertTrue(errors.isEmpty(),errors.toString())
            println("BROWSER_CANVAS2D_UI_DONE")
        } finally {try {running?.close();running?.awaitClosed()}finally{removeMount(mount);foreground.restore();unavailable.restore()}}
        assertEquals(1,app.closes);assertTrue(app.stopped)
    }

    @Test fun autoBackendPreservesStateAndWaitsForCanvasRecovery() = runTest {
        verifyBrowserHostSourceAssets()
        val mount = mount(); val application = Demo()
        val errors = mutableListOf<Throwable>()
        val running = NativeKitBrowser.open(application, BrowserWindowOptions(mount, onError = errors::add))
        try {
            application.count.value = 17
            notifyContextLoss(mount)
            val snapshot = running.readSnapshot()
            assertTrue(snapshot.pixels.toSet().size > 10)
            assertEquals(WgpuBackend.WebGL2, running.capabilities.backend)
            assertEquals(17, application.count.value); assertEquals(1, application.creates)
            assertTrue(errors.isEmpty(), errors.joinToString { it.message.orEmpty() })
        } finally { running.close(); running.awaitClosed(); removeMount(mount) }
    }
    @Test fun sdkOwnsRenderingPointerTextResizeAndShutdown() = runTest {
        verifyBrowserHostSourceAssets()
        val foreground = foregroundFixture()
        val mount = mount(); val application = Demo(); val errors = mutableListOf<Throwable>()
        val running = NativeKitBrowser.open(application, BrowserWindowOptions(mount, onError = errors::add))
        try {
            val initial = running.readSnapshot()
            assertTrue(initial.width >= 390 && initial.height >= 640)
            assertTrue(initial.pixels.toSet().size > 10, "Real fonts and widgets must change rendered pixels")
            val button = assertNotNull(running.window.scene.bounds("increase"))
            tap(mount, button.x + 20f, button.y + 20f)
            assertEquals(1, application.count.value)
            running.readSnapshot()
            val field = assertNotNull(running.window.scene.bounds("field"))
            tap(mount, field.x + 20f, field.y + 20f)
            edit(mount, "Привет 😀 e\u0301", false)
            assertEquals("Привет 😀 e\u0301", application.text.value)
            edit(mount, "日本語 😀", true)
            assertEquals("日本語 😀", application.text.value)
            running.readSnapshot()
            tap(mount, button.x + 20f, button.y + 20f)
            assertEquals(2, application.count.value)
            activateFromKeyboard(mount)
            assertEquals(3, application.count.value)
            running.readSnapshot()
            document.getElementById(mount)!!.setAttribute("style", "position:fixed;left:0;top:0;width:500px;height:420px")
            pause().await()
            val resized = running.readSnapshot()
            assertTrue(resized.width > initial.width && resized.height < initial.height)
            assertEquals(1, application.creates)
            assertTrue(errors.isEmpty(), errors.toString())
        } finally { try { running.close(); running.awaitClosed(); removeMount(mount) } finally { foreground.restore() } }
        assertEquals(1, application.closes)
        assertEquals(LifecycleState.Destroyed, running.window.lifecycle.state.value)
    }

    @Test fun removingTheMountDisposesJobsAndReleasesItsReservation() = runTest {
        verifyBrowserHostSourceAssets()
        val mount = mount(); val first = Demo()
        val running = NativeKitBrowser.open(first, BrowserWindowOptions(mount))
        document.getElementById(mount)!!.textContent = ""
        running.awaitClosed()
        assertTrue(first.stopped); assertEquals(1, first.closes)
        val second = Demo()
        val reopened = NativeKitBrowser.open(second, BrowserWindowOptions(mount))
        try { assertTrue(reopened.readSnapshot().pixels.isNotEmpty()); assertEquals(1, second.creates) }
        finally { reopened.close(); reopened.awaitClosed(); removeMount(mount) }
    }

    @Test fun createFailureClosesThePartialOwnerAndAllowsReopening() = runTest {
        verifyBrowserHostSourceAssets()
        val mount = mount(); var closed = 0
        val broken = object : NativeKitApplication {
            override val identity=com.mcal.platform.ApplicationIdentity("com.nativekit.platform.test","fixtures")
            override fun create(window: ApplicationWindow) {
                kotlin.test.assertNotNull(window.scope.coroutineContext[com.mcal.image.ui.ImageUiOwner])
                error("failed create")
            }
            override fun closed() { closed++ }
        }
        assertFailsWith<IllegalStateException> { NativeKitBrowser.open(broken, BrowserWindowOptions(mount)) }
        assertEquals(1, closed)
        val running = NativeKitBrowser.open(Demo(), BrowserWindowOptions(mount))
        running.close(); running.awaitClosed(); removeMount(mount)
    }
    @Test fun cancellingFontStartupAbortsFetchesAndReleasesTheMount() = runTest {
        verifyBrowserHostSourceAssets()
        val mount = mount(); val application = Demo(); val gate = fontGate()
        val starting = async(start = CoroutineStart.UNDISPATCHED) {
            NativeKitBrowser.open(application, BrowserWindowOptions(mount))
        }
        try {
            gate.started.await(); starting.cancelAndJoin()
            assertEquals(0, gate.pending)
            assertEquals(0, application.creates); assertEquals(0, application.closes)
            assertEquals(0, document.getElementById(mount)!!.childElementCount)
        } finally { gate.restore(); starting.cancelAndJoin() }
        val reopened = NativeKitBrowser.open(Demo(), BrowserWindowOptions(mount))
        reopened.close(); reopened.awaitClosed(); removeMount(mount)
    }

    @Test fun lostWebGlSurfaceReopensWithoutRecreatingApplicationState() = runTest {
        verifyBrowserHostSourceAssets()
        val mount = mount(); val application = Demo(); val errors = mutableListOf<Throwable>()
        val running = NativeKitBrowser.open(application, BrowserWindowOptions(mount, backend = WgpuBackend.WebGL2, onError = errors::add))
        try {
            val button = assertNotNull(running.window.scene.bounds("increase"))
            tap(mount, button.x + 20f, button.y + 20f)
            assertEquals(1, application.count.value)
            val before = canvasId(mount); loseContext(mount)
            val deadline = nowMillis() + 10_000
            while (canvasId(mount) == before) {
                assertTrue(nowMillis() < deadline, "Lost surface was not replaced"); pause().await()
            }
            // Canvas replacement precedes asynchronous device initialization.
            var snapshot = false
            while (!snapshot) {
                assertTrue(nowMillis() < deadline, "Replacement renderer was not initialized"); pause().await()
                try { snapshot = running.readSnapshot().pixels.toSet().size > 10 }
                catch (_: IllegalStateException) {}
            }
            assertEquals(1, application.count.value); assertEquals(1, application.creates)
            assertTrue(errors.isEmpty(), errors.toString())
        } finally { running.close(); running.awaitClosed(); removeMount(mount) }
        assertEquals(1, application.closes)
    }

    @Test fun fullPageWindowFitsTheVisualViewportWhenTheKeyboardChangesIt() = runTest {
        verifyBrowserHostSourceAssets()
        val viewport = viewportFixture()
        var running: BrowserApplication? = null
        try {
            running = NativeKitBrowser.open(Demo())
            val before = running.readSnapshot()
            viewport.resize(); pause().await()
            val resized = running.readSnapshot()
            assertEquals(before.width, resized.width)
            assertTrue(resized.height < before.height)
            val root = document.querySelector("[data-nativekit-canvas]")!!.parentElement!!
            assertEquals(24.0, root.getBoundingClientRect().top)
            assertEquals(360, root.clientHeight)
        } finally { running?.close(); running?.awaitClosed(); viewport.restore() }
    }

    @Test fun failedApplicationShutdownIsReportedAndStillReleasesTheMount() = runTest {
        verifyBrowserHostSourceAssets()
        val mount = mount(); val errors = mutableListOf<Throwable>()
        val application = object : NativeKitApplication {
            override val identity=com.mcal.platform.ApplicationIdentity("com.nativekit.platform.test","fixtures")
            override fun create(window: ApplicationWindow) {
        kotlin.test.assertNotNull(window.scope.coroutineContext[com.mcal.image.ui.ImageUiOwner])}
            override fun closed() { error("failed shutdown") }
        }
        val running = NativeKitBrowser.open(application, BrowserWindowOptions(mount, onError = errors::add))
        running.close()
        val failure = assertFailsWith<IllegalStateException> { running.awaitClosed() }
        assertEquals("failed shutdown", failure.message); assertSame(failure, errors.single())
        val reopened = NativeKitBrowser.open(Demo(), BrowserWindowOptions(mount))
        reopened.close(); reopened.awaitClosed(); removeMount(mount)
    }

    @Test fun embeddedWindowsHaveIndependentInputFocus() = runTest {
        verifyBrowserHostSourceAssets()
        val foreground = foregroundFixture()
        val firstMount = mount(); val secondMount = mount()
        val first = NativeKitBrowser.open(Demo(), BrowserWindowOptions(firstMount))
        val secondApp = Demo()
        val second = NativeKitBrowser.open(secondApp, BrowserWindowOptions(secondMount))
        try {
            releaseDomFocus(); pause().await()
            assertEquals(LifecycleState.Started, first.window.lifecycle.state.value)
            assertEquals(LifecycleState.Started, second.window.lifecycle.state.value)
            val button = assertNotNull(second.window.scene.bounds("increase"))
            tap(secondMount, button.x + 20f, button.y + 20f); notifyDomFocus()
            assertEquals(1, secondApp.count.value)
            assertEquals(LifecycleState.Resumed, second.window.lifecycle.state.value)
            assertEquals(LifecycleState.Started, first.window.lifecycle.state.value)
        } finally {
            try { first.close(); second.close(); first.awaitClosed(); second.awaitClosed() }
            finally { removeMount(firstMount); removeMount(secondMount); foreground.restore() }
        }
    }

}
