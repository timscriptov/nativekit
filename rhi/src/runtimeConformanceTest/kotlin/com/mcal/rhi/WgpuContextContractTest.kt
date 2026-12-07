package com.mcal.rhi

import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest

/** These scenarios use the same public factory and run unchanged on Native and Wasm. */
class WgpuContextContractTest {
    @Test fun uploadsClipsMasksAndPixelOwnership() = runTest {
        WgpuContext.open(65, 33).use { context ->
            assertNotEquals(WgpuBackend.Auto, context.capabilities.backend)
            assertTrue(context.capabilities.maxTextureSize >= 65)
            assertTrue(context.capabilities.renderer.isNotBlank())
            val id = 0xf0000000abcdef17uL
            val bytes = byteArrayOf(0, -1, 0, -1)
            context.upload(id, 1, 1, bytes); bytes.fill(0)
            context.upload(2u, 1, 1, byteArrayOf(-128), mask = true)
            assertEquals(WgpuFrame.Presented, context.render(0xff000000.toInt(), listOf(
                WgpuQuad(Rect(0f, 0f, 33f, 33f), 0xffff0000.toInt(), clip = Rect(0f, 0f, 20f, 33f)),
                WgpuQuad(Rect(33f, 0f, 32f, 33f), -1, WgpuBrush.Image, image = id),
                WgpuQuad(Rect(22f, 0f, 9f, 33f), 0xff0000ff.toInt(), WgpuBrush.Glyph, image = 2u),
            )))
            val image = context.readSnapshot()
            assertEquals(65, image.width); assertEquals(33, image.height)
            near(image, 10, 16, 255, 0, 0, 255)
            near(image, 21, 16, 0, 0, 0, 255)
            near(image, 25, 16, 0, 0, 128, 255)
            near(image, 50, 16, 0, 255, 0, 255)
            val saved = image.pixels.copyOf()
            context.render(0, listOf(WgpuQuad(Rect(0f, 0f, 65f, 33f), 0x80402010.toInt())))
            near(context.readSnapshot(), 32, 16, 32, 16, 8, 128)
            assertContentEquals(saved, image.pixels)
        }
    }

    @Test fun snapshotsRetainDimensionsAcrossResizeAndSuspension() = runTest {
        WgpuContext.open(65, 33).use { context ->
            context.render(0xff123456.toInt(), emptyList())
            val pending = async(start = CoroutineStart.UNDISPATCHED) { context.readSnapshot() }
            context.resize(17, 19, 2f)
            context.render(0xffabcdef.toInt(), emptyList())
            val before = pending.await()
            assertEquals(65, before.width); assertEquals(33, before.height)
            near(before, 64, 32, 18, 52, 86, 255)
            val after = context.readSnapshot()
            assertEquals(17, after.width); assertEquals(19, after.height)
            near(after, 16, 18, 171, 205, 239, 255)
            context.resize(0, 0)
            assertEquals(WgpuFrame.Suspended, context.render(0, emptyList()))
            context.resize(17, 19)
            assertEquals(WgpuFrame.Presented, context.render(-1, emptyList()))
            near(context.readSnapshot(), 8, 8, 255, 255, 255, 255)
        }
    }

    @Test fun failedFrameAndSiblingClosePreserveTheLiveOwner() = runTest {
        val first = WgpuContext.open(16, 16)
        val second = WgpuContext.open(16, 16)
        try {
            first.render(0xffaabbcc.toInt(), emptyList())
            second.render(0xff123456.toInt(), emptyList())
            val saved = second.readSnapshot().pixels
            assertFailsWith<WgpuException> {
                second.render(0, listOf(WgpuQuad(Rect(0f, 0f, 16f, 16f), -1, WgpuBrush.Image, image = 999u)))
            }
            assertContentEquals(saved, second.readSnapshot().pixels)
            first.close(); first.close()
            assertEquals(-2, assertFailsWith<WgpuException> { first.render(0, emptyList()) }.status)
            assertEquals(-2, assertFailsWith<WgpuException> { first.readSnapshot() }.status)
            near(second.readSnapshot(), 8, 8, 18, 52, 86, 255)
        } finally { first.close(); second.close() }
    }

    @Test fun invalidInputAndCancelledCreationDoNotRequirePlatformAdapters() = runTest {
        assertFailsWith<IllegalArgumentException> { WgpuContext.open(0, 10) }
        assertFailsWith<IllegalArgumentException> { WgpuContext.open(10, 10, Float.NaN) }
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            currentCoroutineContext().cancel()
            WgpuContext.open(16, 16)
        }
        assertFailsWith<CancellationException> { cancelled.await() }
        WgpuContext.open(16, 16).use { context ->
            assertFailsWith<IllegalArgumentException> { context.upload(0u, 1, 1, byteArrayOf(0)) }
            assertFailsWith<IllegalArgumentException> { context.resize(-1, 1) }
            context.render(0xff123456.toInt(), emptyList())
            near(context.readSnapshot(), 8, 8, 18, 52, 86, 255)
        }
    }
}

internal fun near(image: WgpuSnapshot, x: Int, y: Int, vararg expected: Int) {
    val actual = image.pixels.sliceArray((y * image.width + x) * 4 until (y * image.width + x + 1) * 4)
        .map { it.toInt() and 255 }
    assertTrue(actual.zip(expected.toList()).all { (a, b) -> kotlin.math.abs(a - b) <= 1 }, "$actual != ${expected.toList()}")
}
