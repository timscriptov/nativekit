@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.rhi

import kotlin.test.*
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.posix.getenv

class NativeWgpuContextTest {
    private fun open(): NativeWgpuContext = NativeWgpuContext.open(37,19,software=true,
        libraryPath=checkNotNull(getenv("NATIVEKIT_WGPU_LIBRARY")) { "Supply the compiled Rust renderer through NATIVEKIT_WGPU_LIBRARY" }.toKString())

    @Test fun typedCommandsCrossTheRustBoundaryAndPreserveClipsAndUploads() {
        val context=open()
        try {
            assertEquals(WgpuBackend.Vulkan,context.capabilities.backend)
            assertNotEquals(true, context.capabilities.hardwareAccelerated)
            val source=byteArrayOf(0,-1,0,-1)
            context.upload(7u,1,1,source);source.fill(0)
            val red=WgpuQuad(Rect(0f,0f,37f,19f),0xffff0000.toInt(),clip=Rect(0f,0f,18f,19f))
            val image=WgpuQuad(Rect(18f,0f,19f,19f),-1,WgpuBrush.Image,image=7u)
            assertEquals(WgpuFrame.Presented,context.render(0xff0000ff.toInt(),listOf(red,image)))
            val before=context.readPixels()
            assertEquals(37*19*4,before.size)
            assertContentEquals(byteArrayOf(-1,0,0,-1),before.copyOfRange((10*37+10)*4,(10*37+10)*4+4))
            assertContentEquals(byteArrayOf(0,-1,0,-1),before.copyOfRange((10*37+30)*4,(10*37+30)*4+4))
            context.removeImage(7u)
            assertEquals(-1,assertFailsWith<WgpuException> { context.render(-1,listOf(image)) }.status)
            assertContentEquals(before,context.readPixels())
        } finally { context.close() }
        context.close()
        assertFailsWith<IllegalStateException> { context.render(0,emptyList()) }
    }

    @Test fun failedForeignThreadCloseLeavesTheOwnerUsableAndDetachedFramesStaySuspended() = runBlocking {
        val context=open()
        try {
            withContext(Dispatchers.Default) {
                assertEquals(-3,assertFailsWith<WgpuException> { context.close() }.status)
            }
            assertEquals(WgpuFrame.Presented,context.render(0xff123456.toInt(),emptyList()))
            context.resize(0,0)
            assertEquals(WgpuFrame.Suspended,context.render(0,emptyList()))
            context.resize(37,19)
            assertEquals(WgpuFrame.Presented,context.render(0,emptyList()))
            context.detach();context.resize(37,19)
            assertEquals(WgpuFrame.Suspended,context.render(0,emptyList()))
        } finally { context.close() }
    }
}
