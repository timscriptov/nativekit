@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.capture.apple

import com.mcal.capture.VideoFrame
import kotlinx.cinterop.*
import platform.CoreFoundation.*
import platform.CoreGraphics.*
import platform.ImageIO.*
import kotlin.test.*

class AppleCaptureJpegTest {
    @Test fun realImageIoEncoderPreservesOwnedRgbaInputAndProducesARedJpeg() {
        val pixels=ByteArray(8*8*4){index->if(index%4==0||index%4==3)255.toByte()else 0}
        val original=pixels.copyOf()
        val encoded=captureJpeg(VideoFrame(8,8,pixels,1))
        assertContentEquals(original,pixels)
        assertEquals(255,encoded[0].toInt()and 255);assertEquals(216,encoded[1].toInt()and 255)
        val data=encoded.usePinned{checkNotNull(CFDataCreate(kCFAllocatorDefault,it.addressOf(0).reinterpret(),encoded.size.toLong()))}
        try {
            val source=checkNotNull(CGImageSourceCreateWithData(data,null))
            try {
                val image=checkNotNull(CGImageSourceCreateImageAtIndex(source,0u,null))
                try {
                    assertEquals(8uL,CGImageGetWidth(image));assertEquals(8uL,CGImageGetHeight(image))
                    val color=checkNotNull(CGColorSpaceCreateDeviceRGB())
                    try {
                        val decoded=ByteArray(8*8*4)
                        decoded.usePinned{bytes->
                            val context=checkNotNull(CGBitmapContextCreate(bytes.addressOf(0),8u,8u,8u,32u,color,kCGBitmapByteOrder32Big or kCGImageAlphaPremultipliedLast))
                            try{CGContextDrawImage(context,CGRectMake(0.0,0.0,8.0,8.0),image)}finally{CGContextRelease(context)}
                        }
                        assertTrue((decoded[0].toInt()and 255)>230)
                        assertTrue((decoded[1].toInt()and 255)<30);assertTrue((decoded[2].toInt()and 255)<30)
                    }finally{CGColorSpaceRelease(color)}
                }finally{CGImageRelease(image)}
            }finally{CFRelease(source)}
        }finally{CFRelease(data)}
    }
}
