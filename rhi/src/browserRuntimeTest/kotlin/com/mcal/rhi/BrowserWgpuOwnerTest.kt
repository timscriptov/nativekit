@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.rhi

import kotlin.js.*
import kotlin.test.*
import kotlinx.browser.document
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest

private external interface GpuGate : JsAny {
    val started: Promise<JsBoolean>
    fun release()
    fun restore()
}

/** Delay one real browser operation to make cancellation races deterministic. */
private fun gpuGate(kind: String): GpuGate = js("""{
    const prototype=kind==='map' ? globalThis.GPUBuffer.prototype : globalThis.GPU.prototype;
    const name=kind==='map' ? 'mapAsync' : 'requestAdapter', original=prototype[name];
    let first=true, entered, release;
    const started=new Promise(resolve=>entered=resolve), gate=new Promise(resolve=>release=resolve);
    prototype[name]=function(...args) {
        const result=original.apply(this,args);
        if(!first)return result;
        first=false;entered(true);return result.then(value=>gate.then(()=>value));
    };
    return {started, release, restore(){prototype[name]=original;release();}};
}""")
private fun realPause(): Promise<JsBoolean> = js("new Promise(resolve=>setTimeout(()=>resolve(true),20))")

private external interface RealGpuDevices : JsAny {
    val count: Int
    fun destroy(index: Int): Promise<JsBoolean>
    fun distinct(first: Int, second: Int): Boolean
    fun restore()
}

/** Capture only devices actually created by the original browser API. */
private fun captureRealGpuDevices(): RealGpuDevices = js("""{
    const prototype=globalThis.GPUAdapter.prototype, original=prototype.requestDevice, devices=[];
    prototype.requestDevice=function(...args) {
        return original.apply(this,args).then(device=>{devices.push(device);return device;});
    };
    return {get count(){return devices.length;},
        async destroy(index){const device=devices[index];if(!device)throw new Error('Missing real GPUDevice');
            device.destroy();const info=await device.lost;return info.reason==='destroyed';},
        distinct(first,second){return !!devices[first]&&!!devices[second]&&devices[first]!==devices[second];},
        restore(){prototype.requestDevice=original;}};
}""")

private external interface GpuClassificationFixture : JsAny { fun restore() }
private fun unknownGpuClassification(): Promise<GpuClassificationFixture> = js("""(async()=>{
    const module=await import(/* webpackIgnore: true */ new URL('nativekit/renderer/0.1.0-alpha.1/renderer.js',document.baseURI).href);
    const prototype=module.WebRenderer.prototype,descriptor=Object.getOwnPropertyDescriptor(prototype,'hardwareAccelerated');
    Object.defineProperty(prototype,'hardwareAccelerated',{configurable:true,get(){return undefined;}});
    return {restore(){Object.defineProperty(prototype,'hardwareAccelerated',descriptor);}};
})()""")

class BrowserWgpuOwnerTest {
    @Test fun freshSourceAssets() = runTest {
        assertTrue(verifyRendererBrowserGateEnvironment().matches(Regex("[0-9a-f]{64}")))
    }

    @Test fun unavailableAdapterClassificationStaysUnknownAcrossTheBrowserBridge() = runTest {
        verifyRendererBrowserGateEnvironment()
        val privacy = unknownGpuClassification().await()
        try {
            WgpuContext.open(17, 19, backend = WgpuBackend.WebGL2).use { context ->
                assertEquals(WgpuBackend.WebGL2, context.capabilities.backend)
                assertNull(context.capabilities.hardwareAccelerated)
                context.render(0xff123456.toInt(), emptyList())
                near(context.readSnapshot(), 8, 8, 18, 52, 86, 255)
            }
        } finally { privacy.restore() }
    }

    @Test fun cancelledReadbackReleasesItsSlotWithoutClosingTheRenderer() = runTest {
        verifyRendererBrowserGateEnvironment()
        val context = WgpuContext.open(17, 19, backend = WgpuBackend.WebGPU)
        val gate = gpuGate("map")
        try {
            context.render(0xff123456.toInt(), emptyList())
            val pending = async(start = CoroutineStart.UNDISPATCHED) { context.readSnapshot() }
            gate.started.await()
            pending.cancelAndJoin()
            assertTrue(pending.isCancelled)
            realPause().await()
            val snapshots = List(4) { async(start = CoroutineStart.UNDISPATCHED) { context.readSnapshot() } }.awaitAll()
            snapshots.forEach { near(it, 16, 18, 18, 52, 86, 255) }
            gate.restore()
            context.render(0xff00ff00.toInt(), emptyList())
            near(context.readSnapshot(), 8, 8, 0, 255, 0, 255)
        } finally { gate.restore(); context.close() }
    }

    @Test fun closeRejectsPendingSnapshotAndLeavesSiblingUsable() = runTest {
        verifyRendererBrowserGateEnvironment()
        val context = WgpuContext.open(17, 19)
        val second = WgpuContext.open(17, 19)
        try {
            context.render(-1, emptyList()); second.render(0xff123456.toInt(), emptyList())
            val pending = async(start = CoroutineStart.UNDISPATCHED) { runCatching { context.readSnapshot() } }
            context.close()
            assertEquals(-2, (pending.await().exceptionOrNull() as WgpuException).status)
            near(second.readSnapshot(), 8, 8, 18, 52, 86, 255)
        } finally { context.close(); second.close() }
    }

    @Test fun realDeviceLossPreservesSiblingAndRecreatedDevice() = runTest {
        verifyRendererBrowserGateEnvironment()
        val devices = captureRealGpuDevices()
        var first: WgpuContext? = null
        var sibling: WgpuContext? = null
        var replacement: WgpuContext? = null
        try {
            val owner = WgpuContext.open(17, 19, backend = WgpuBackend.WebGPU).also { first = it }
            val other = WgpuContext.open(17, 19, backend = WgpuBackend.WebGPU).also { sibling = it }
            assertEquals(2, devices.count)
            assertTrue(devices.distinct(0, 1))
            owner.render(0xff123456.toInt(), emptyList())
            other.render(0xff00ff00.toInt(), emptyList())
            assertTrue(devices.destroy(0).await().toBoolean())
            var status: Int? = null
            for (attempt in 0 until 150) {
                status = (runCatching { owner.render(-1, emptyList()) }.exceptionOrNull() as? WgpuException)?.status
                if (status == -4) break
                realPause().await()
            }
            assertEquals(-4, status, "A destroyed live GPUDevice must report device loss")
            assertEquals(-4, (runCatching { owner.readSnapshot() }.exceptionOrNull() as WgpuException).status)
            near(other.readSnapshot(), 8, 8, 0, 255, 0, 255)
            owner.close(); first = null
            val recreated = WgpuContext.open(17, 19, backend = WgpuBackend.WebGPU).also { replacement = it }
            assertEquals(3, devices.count)
            assertTrue(devices.distinct(0, 2)); assertTrue(devices.distinct(1, 2))
            recreated.render(0xff123456.toInt(), emptyList())
            near(recreated.readSnapshot(), 8, 8, 18, 52, 86, 255)
            near(other.readSnapshot(), 8, 8, 0, 255, 0, 255)
        } finally { replacement?.close(); sibling?.close(); first?.close(); devices.restore() }
    }

    @Test fun closeWhileRealMapIsPendingPreservesSibling() = runTest {
        verifyRendererBrowserGateEnvironment()
        val first = WgpuContext.open(17, 19, backend = WgpuBackend.WebGPU)
        val sibling = WgpuContext.open(17, 19, backend = WgpuBackend.WebGPU)
        val gate = gpuGate("map")
        try {
            first.render(-1, emptyList()); sibling.render(0xff123456.toInt(), emptyList())
            val pending = async(start = CoroutineStart.UNDISPATCHED) { runCatching { first.readSnapshot() } }
            gate.started.await()
            first.close()
            assertEquals(-2, (pending.await().exceptionOrNull() as WgpuException).status)
            gate.restore()
            near(sibling.readSnapshot(), 8, 8, 18, 52, 86, 255)
        } finally { gate.restore(); first.close(); sibling.close() }
    }

    @Test fun cancelledCreationClosesTheLateContextAndReleasesItsCanvas() = runTest {
        verifyRendererBrowserGateEnvironment()
        val canvas = document.createElement("canvas").also { it.id = "nativekit-late-gpu-test" }
        document.body!!.appendChild(canvas)
        val gate = gpuGate("adapter")
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            WgpuContext.openForCanvas(canvas.id, 17, 19, backend = WgpuBackend.WebGPU)
        }
        try {
            gate.started.await(); pending.cancelAndJoin(); gate.restore()
            var reopened: WgpuContext? = null
            for (attempt in 0 until 150) {
                try { reopened = WgpuContext.openForCanvas(canvas.id, 17, 19, backend = WgpuBackend.WebGPU); break }
                catch (error: WgpuException) { if (error.status != -6) throw error }
                realPause().await()
            }
            checkNotNull(reopened) { "Cancelled GPU initialization retained its canvas" }.use {
                it.render(0xff123456.toInt(), emptyList()); near(it.readSnapshot(), 8, 8, 18, 52, 86, 255)
            }
        } finally { gate.restore(); pending.cancelAndJoin(); canvas.parentNode?.removeChild(canvas) }
    }
}
