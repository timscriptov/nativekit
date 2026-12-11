@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.platform.browser

import com.mcal.ui.*
import com.mcal.ui.runtime.*
import com.mcal.ui.layout.Arrangement
import com.mcal.ui.unit.dp

import com.mcal.assets.AssetSource
import com.mcal.image.ui.AsyncImage
import com.mcal.image.ui.ImageUiOwner
import com.mcal.platform.*
import com.mcal.rhi.WgpuBackend
import com.mcal.ui.Modifier
import kotlinx.browser.document
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.js.*
import kotlin.test.*

private external interface ImageWorkerProbe:JsAny {val active:Int;fun restore()}
private fun imageWorkerProbe():ImageWorkerProbe=js("""{
    const Original=globalThis.Worker,live=new Set();
    function Tracked(url,options){
        const worker=new Original(url,options);
        if(String(url).includes('/nativekit-image-worker.mjs')){
            live.add(worker);const terminate=worker.terminate.bind(worker);
            worker.terminate=()=>{live.delete(worker);return terminate();};
        }
        return worker;
    }
    Tracked.prototype=Original.prototype;Object.setPrototypeOf(Tracked,Original);globalThis.Worker=Tracked;
    return {get active(){return live.size;},restore(){globalThis.Worker=Original;for(const worker of [...live])worker.terminate();}};
}""")
private fun imagePause():Promise<JsBoolean> = js("new Promise(resolve=>setTimeout(()=>resolve(true),20))")
private fun imageNow():Double=js("performance.now()")

/** Actual SDK host + asset loader + image worker + canvas resolver gate. */
class BrowserAsyncImageWindowTest {
    @Test fun sdkHostInstallsOwnerRendersStraightAlphaAndJoinsImageWorkersOnClose()=runTest {
        verifyBrowserHostSourceAssets()
        val id="nativekit-image-host-gate"
        val mount=document.createElement("div");mount.id=id;mount.setAttribute("style","position:fixed;left:0;top:0;width:64px;height:64px");document.body!!.appendChild(mount)
        val probe=imageWorkerProbe();val errors=mutableListOf<Throwable>();var running:BrowserApplication?=null
        val source=AssetSource.Bytes("89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c4890000000d49444154789c63f8cfc0d00000048101802c55ceb00000000049454e44ae426082".chunked(2).map{it.toInt(16).toByte()}.toByteArray())
        val application=object:NativeKitApplication {
            override fun create(window:ApplicationWindow){
                assertNotNull(window.scope.coroutineContext[ImageUiOwner])
                window.setContent {Surface(Modifier.fillMaxSize(),color=0xff000000.toInt(),radius=0.dp){
                    AsyncImage(source,Modifier.fillMaxSize(),loading={},error={errors.add(AssertionError("AsyncImage: $it"))})
                }}
            }
        }.withIdentity(ApplicationIdentity("com.nativekit.image.browser.test","image-gate"))
        try {
            val host=NativeKitBrowser.open(application,BrowserWindowOptions(id,WgpuBackend.Canvas2D,onError=errors::add));running=host
            val window=host.window;val until=imageNow()+10_000;var rendered=false
            while(!rendered){
                assertTrue(errors.isEmpty(),errors.joinToString{it.message ?: "error"});assertTrue(imageNow()<until,"SDK AsyncImage never reached the host canvas")
                val frame=host.readSnapshot();val at=((frame.height/2)*frame.width+frame.width/2)*4
                val red=frame.pixels[at].toInt()and 255;val green=frame.pixels[at+1].toInt()and 255;val blue=frame.pixels[at+2].toInt()and 255
                rendered=red in 120..135&&green<=3&&blue<=3
                if(!rendered)imagePause().await()
            }
            assertEquals(1,probe.active)
            host.close();host.awaitClosed();assertEquals(0,probe.active)
            assertFailsWith<IllegalStateException>{checkNotNull(window.imageResources).context}
        }finally{
            running?.close();withContext(NonCancellable){try{running?.awaitClosed()}finally{probe.restore();mount.parentNode?.removeChild(mount)}}
        }
    }
    @Test fun unidentifiedManualLaunchFailsBeforeMountingSdkDom()=runTest {
        verifyBrowserHostSourceAssets()
        val before=document.body!!.childElementCount
        assertFailsWith<IllegalArgumentException>{NativeKitBrowser.open(object:NativeKitApplication{override fun create(window:ApplicationWindow){error("unreachable")}})}
        assertEquals(before,document.body!!.childElementCount)
    }
}
