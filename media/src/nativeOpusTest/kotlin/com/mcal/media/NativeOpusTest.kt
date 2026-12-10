@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.media

import com.mcal.io.NativeFiles
import kotlinx.cinterop.toKString
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import platform.posix.getenv
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

/** Real shared-library ABI and Kotlin IO ownership, using independent libopus references. */
class NativeOpusTest {
    @Test fun containersAndSurroundMatchReferenceAndSeekThroughCommonApi()=runTest(timeout=60.seconds) { withContext(Dispatchers.Default) {
        val directory=checkNotNull(getenv("NATIVEKIT_OPUS_FIXTURES")?.toKString()) { "Generate fixtures with tests/fixtures-opus.mjs" }
        val runtime=openMediaRuntime()
        try {
            for((name,channels) in listOf("celt.opus" to 2,"celt.webm" to 2,"live.webm" to 2,
                "laced-xiph.webm" to 2,"laced-fixed.webm" to 2,"laced-ebml.webm" to 2,"celt.mp4" to 2,
                "silk.opus" to 1,"hybrid.opus" to 1,"surround.opus" to 6,"gain.opus" to 2,"gain.mp4" to 2,
                "channels-3.opus" to 3,"channels-4.opus" to 4,"channels-5.opus" to 5,"channels-7.opus" to 7,"channels-8.opus" to 8)) {
                val referenceSource=NativeFiles.openRead("$directory/$name.f32")
                val reference=try {
                    val size=referenceSource.size();assertTrue(size in 1..4_000_000)
                    ByteArray(size.toInt()).also { bytes ->
                        var at=0
                        while(at<bytes.size) { val n=referenceSource.readAt(at.toLong(),bytes,at,minOf(65536,bytes.size-at));assertTrue(n>0);at+=n }
                    }
                } finally { referenceSource.closeAndJoin() }
                fun expected(sample:Int):Float {
                    val offset=sample*4;var bits=0
                    for(byte in 0..3) bits=bits or ((reference[offset+byte].toInt() and 255) shl (byte*8))
                    return Float.fromBits(bits).coerceIn(-1f,1f)
                }
                val decoder=runtime.openAudio(NativeFiles.openRead("$directory/$name"))
                try {
                    assertEquals("opus",decoder.info.codec);assertEquals(48000,decoder.info.format.sampleRate);assertEquals(channels,decoder.info.format.channels)
                    val buffer=FloatArray(257*channels);val first=decoder.info.firstFrame;var frames=0L
                    while(true) {
                        val read=decoder.read(buffer);assertEquals(first+frames,read.firstFrame,name)
                        for(i in 0 until read.frames*channels) assertEquals(expected(frames.toInt()*channels+i),buffer[i],.0001f,name)
                        frames+=read.frames;if(read.end)break;assertTrue(read.frames>0)
                    }
                    assertEquals(reference.size.toLong(),frames*channels*4,name)
                    for(offset in listOf(0L,17L,10001L,frames-1)) {
                        val target=first+offset;assertEquals(target,decoder.seek(target),name)
                        val read=decoder.read(buffer);assertEquals(target,read.firstFrame,name);assertTrue(read.frames>0)
                        for(i in 0 until read.frames*channels) assertEquals(expected(offset.toInt()*channels+i),buffer[i],.0001f,"$name seek $target")
                    }
                    println("MEDIA_OPUS_KOTLIN_NATIVE_DONE file=$name channels=$channels frames=$frames seeks=4")
                } finally { decoder.closeAndJoin() }
            }
        } finally { runtime.closeAndJoin() }
    } }
}
