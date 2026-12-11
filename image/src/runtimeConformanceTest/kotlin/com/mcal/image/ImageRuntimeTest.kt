package com.mcal.image

import com.mcal.assets.AssetBytes
import kotlinx.coroutines.test.runTest
import kotlin.test.*

/** Independent PNG wire fixture, exercised through the real native or browser driver. */
class ImageRuntimeTest {
    private fun png() = "89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c4890000000d49444154789c63f8cfc0d00000048101802c55ceb00000000049454e44ae426082"
        .chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun straightAlphaSurvivesEndResetAndClose() = runTest {
        val sequence=ImageSequence.open(AssetBytes(png()),ImageLimits(maxEncodedBytes=1024,maxDecodeBytes=4096,maxDimension=1))
        try {
            assertEquals(ImageInfo(1,1,false,ImageFormat.Png),sequence.info)
            val first=assertNotNull(sequence.nextFrame())
            assertContentEquals(byteArrayOf(-1,0,0,-128),first.rgba())
            assertNull(sequence.nextFrame())
            sequence.reset()
            assertContentEquals(first.rgba(),assertNotNull(sequence.nextFrame()).rgba())
            assertContentEquals(byteArrayOf(-1,0,0,-128),first.rgba())
        } finally { sequence.closeAndJoin() }
        sequence.closeAndJoin()
        assertFailsWith<IllegalStateException>{sequence.nextFrame()}
    }

    @Test fun invalidContainerFailsWithoutPublishingASequence() = runTest {
        assertFails { ImageSequence.open(AssetBytes(byteArrayOf(1,2,3,4))) }
    }
}
