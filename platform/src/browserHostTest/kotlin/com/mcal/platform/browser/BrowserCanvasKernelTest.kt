package com.mcal.platform.browser

import com.mcal.rhi.*
import kotlinx.browser.document
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class BrowserCanvasKernelTest {
    @Test fun pixelsMasksClipsReadbackAndClosedOwnersFollowTheSharedContract()=runTest {
        verifyBrowserHostSourceAssets()
        val context=WgpuContext.open(65,33,backend=WgpuBackend.Canvas2D)
        try {
            assertEquals(WgpuBackend.Canvas2D,context.capabilities.backend)
            val pixels=byteArrayOf(0,-1,0,-1);val id=0xf0000000abcdef17uL
            context.upload(id,1,1,pixels);pixels.fill(0)
            context.upload(2u,1,1,byteArrayOf(-128),mask=true)
            context.render(0xff000000.toInt(),listOf(
                WgpuQuad(Rect(0f,0f,33f,33f),0xffff0000.toInt(),clip=Rect(0f,0f,20f,33f)),
                WgpuQuad(Rect(33f,0f,32f,33f),-1,WgpuBrush.Image,image=id),
                WgpuQuad(Rect(22f,0f,9f,33f),0xff0000ff.toInt(),WgpuBrush.Glyph,image=2u)))
            val first=context.readSnapshot();near(first,10,16,255,0,0,255);near(first,21,16,0,0,0,255)
            near(first,25,16,0,0,128,255);near(first,50,16,0,255,0,255)
            val saved=first.pixels.copyOf()
            assertFailsWith<WgpuException>{context.render(0,listOf(WgpuQuad(Rect(0f,0f,1f,1f),-1,WgpuBrush.Image,image=999u)))}
            assertContentEquals(saved,context.readSnapshot().pixels)
            context.render(0,listOf(WgpuQuad(Rect(0f,0f,65f,33f),0x80402010.toInt())))
            near(context.readSnapshot(),32,16,32,16,8,128)
            context.upload(3u,1,1,byteArrayOf(64,-128,-1,-1))
            context.render(0,listOf(WgpuQuad(Rect(0f,0f,65f,33f),0x804080ff.toInt(),WgpuBrush.Image,image=3u)))
            near(context.readSnapshot(),32,16,8,32,128,128)
            context.render(0xff123456.toInt(),emptyList())
            val pending=async(start=CoroutineStart.UNDISPATCHED){context.readSnapshot()}
            context.resize(17,19,2f);context.render(0xffabcdef.toInt(),emptyList())
            val old=pending.await();assertEquals(65,old.width);assertEquals(33,old.height);near(old,64,32,18,52,86,255)
            context.resize(0,0);assertEquals(WgpuFrame.Suspended,context.render(0,emptyList()))
            context.resize(17,19);context.render(-1,emptyList())
            val closing=async(start=CoroutineStart.UNDISPATCHED){runCatching{context.readSnapshot()}}
            context.close();assertEquals(-2,(closing.await().exceptionOrNull() as WgpuException).status)
            println("BROWSER_CANVAS2D_KERNEL_DONE")
        } finally {context.close()}
    }
    @Test fun oneCanvasHasOneOwnerAndCanBeReopenedAfterClose()=runTest {
        verifyBrowserHostSourceAssets()
        val canvas=document.createElement("canvas");canvas.id="nativekit-canvas-owner-test";document.body!!.appendChild(canvas)
        var owner:WgpuContext?=null
        try {
            val first=WgpuContext.openForCanvas(canvas.id,16,16,backend=WgpuBackend.Canvas2D);owner=first
            assertEquals(-6,assertFailsWith<WgpuException>{WgpuContext.openForCanvas(canvas.id,16,16,backend=WgpuBackend.Canvas2D)}.status)
            first.render(-1,emptyList());near(first.readSnapshot(),8,8,255,255,255,255)
            assertFailsWith<WgpuException>{first.resize(4097,1)}
            first.close();val second=WgpuContext.openForCanvas(canvas.id,16,16,backend=WgpuBackend.Canvas2D);owner=second
            second.render(0xff123456.toInt(),emptyList());near(second.readSnapshot(),8,8,18,52,86,255)
            println("BROWSER_CANVAS2D_OWNER_DONE")
        } finally {owner?.close();canvas.parentNode?.removeChild(canvas)}
    }
    private fun near(image:WgpuSnapshot,x:Int,y:Int,vararg expected:Int) {
        val offset=(y*image.width+x)*4
        val actual=(0..3).map{image.pixels[offset+it].toInt() and 255}
        assertTrue(actual.zip(expected.toList()).all{(a,b)->kotlin.math.abs(a-b)<=1},"$actual != ${expected.toList()}")
    }
}
