@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class,com.mcal.image.ImageHostApi::class)
package com.mcal.platform.linux

import com.mcal.assets.AssetBytes
import com.mcal.image.*
import kotlinx.cinterop.*
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runTest
import platform.posix.*
import kotlin.test.*

/** Existing Linux host/runtime gate. Requires fresh Root configured by the SDK test harness. */
class NativeImageRuntimeBindingTest {
    private fun png()="89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c4890000000d49444154789c636065636f000000b9009345e382190000000049454e44ae426082".chunked(2).map{it.toInt(16).toByte()}.toByteArray()
    @Test fun explicitMissingOrIncompatibleLibraryNeverFallsBackToWorkingDefault()=runTest {
        val limits=ImageLimits(maxEncodedBytes=1024,maxDecodeBytes=4096,maxDimension=1,maxFrames=1)
        suspend fun workingDefault(){val image=ImageSequence.open(AssetBytes(png()),limits);try{assertContentEquals(byteArrayOf(5,6,7,128.toByte()),checkNotNull(image.nextFrame()).rgba())}finally{image.closeAndJoin()}}
        workingDefault()
        val directory=memScoped{checkNotNull(mkdtemp("/tmp/nativekit-image-binding-XXXXXX".cstr.getPointer(this))).toKString()}
        val invalid="$directory/incompatible.so"
        try {
            withContext(NativeImageRuntime.context("$directory/missing.so")){assertFailsWith<IllegalStateException>{ImageSequence.open(AssetBytes(png()),limits)}}
            val file=checkNotNull(fopen(invalid,"wb"));try{val bytes="not a runtime".encodeToByteArray();bytes.usePinned{assertEquals(bytes.size.toULong(),fwrite(it.addressOf(0),1u,bytes.size.toULong(),file))}}finally{fclose(file)}
            withContext(NativeImageRuntime.context(invalid)){assertFailsWith<IllegalStateException>{ImageSequence.open(AssetBytes(png()),limits)}}
            workingDefault()
        }finally{unlink(invalid);rmdir(directory)}
    }
}
