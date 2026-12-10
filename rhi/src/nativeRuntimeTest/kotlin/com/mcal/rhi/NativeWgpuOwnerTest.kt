package com.mcal.rhi

import kotlin.test.*
import kotlinx.coroutines.*

class NativeWgpuOwnerTest {
    @Test fun browserBackendsFailWithATypedUnsupportedErrorOnNative() = runBlocking {
        for (backend in listOf(WgpuBackend.WebGPU, WgpuBackend.WebGL2, WgpuBackend.Canvas2D)) {
            assertEquals(-6, assertFailsWith<WgpuException> { WgpuContext.open(16, 16, backend = backend) }.status)
        }
    }

    @Test fun foreignThreadCannotDisposeTheDefaultFactoryOwner() = runBlocking {
        val context = WgpuContext.open(16, 16)
        try {
            withContext(Dispatchers.Default) {
                assertEquals(-3, assertFailsWith<WgpuException> { context.close() }.status)
            }
            context.render(0xff123456.toInt(), emptyList())
            near(context.readSnapshot(), 8, 8, 18, 52, 86, 255)
        } finally { context.close() }
    }
}
