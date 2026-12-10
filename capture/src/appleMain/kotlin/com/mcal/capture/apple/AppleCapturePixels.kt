@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.capture.apple

import com.mcal.capture.*
import kotlinx.cinterop.*
import platform.CoreFoundation.*
import platform.CoreGraphics.*
import platform.CoreMedia.*
import platform.CoreVideo.*
import platform.ImageIO.*

internal const val MAX_CAPTURE_PIXELS = 4 * 1024 * 1024
internal fun captureFrame(sample:CMSampleBufferRef,serial:Long,resource:String):VideoFrame {
    val pixels=CMSampleBufferGetImageBuffer(sample) ?: throw CaptureException(CaptureErrorCode.Device,"Camera sample has no image")
    if(CVPixelBufferGetPixelFormatType(pixels)!=kCVPixelFormatType_32BGRA)throw CaptureException(CaptureErrorCode.Unsupported,"Camera did not provide BGRA pixels")
    val rawWidth=CVPixelBufferGetWidth(pixels);val rawHeight=CVPixelBufferGetHeight(pixels)
    require(rawWidth in 1uL..4096uL&&rawHeight in 1uL..4096uL&&rawWidth*rawHeight<=MAX_CAPTURE_PIXELS.toULong())
    val width=rawWidth.toInt();val height=rawHeight.toInt()
    val rawStride=CVPixelBufferGetBytesPerRow(pixels)
    require(rawStride>=(width*4).toULong()&&rawStride<=65536uL&&rawStride*rawHeight<=64uL*1024uL*1024uL)
    val stride=rawStride.toInt()
    val status=CVPixelBufferLockBaseAddress(pixels,kCVPixelBufferLock_ReadOnly)
    if(status!=0)throw CaptureFailure("lock camera pixels",status)
    try {
        val data=CVPixelBufferGetBaseAddress(pixels)?.reinterpret<UByteVar>() ?: throw CaptureException(CaptureErrorCode.Device,"Camera pixels are unavailable")
        val rgba=ByteArray(width*height*4)
        for(y in 0 until height)for(x in 0 until width){val source=y*stride+x*4;val target=(y*width+x)*4
            rgba[target]=data[source+2].toByte();rgba[target+1]=data[source+1].toByte();rgba[target+2]=data[source].toByte();rgba[target+3]=data[source+3].toByte()
        }
        return VideoFrame(width,height,rgba,serial,resource)
    } finally {CVPixelBufferUnlockBaseAddress(pixels,kCVPixelBufferLock_ReadOnly)}
}
internal fun captureJpeg(frame:VideoFrame):ByteArray {
    require(frame.width>0&&frame.height>0&&frame.width.toLong()*frame.height<=MAX_CAPTURE_PIXELS&&frame.rgba.size.toLong()==frame.width.toLong()*frame.height*4)
    val data=frame.rgba.usePinned { CFDataCreate(kCFAllocatorDefault,it.addressOf(0).reinterpret(),frame.rgba.size.toLong()) }
        ?: throw CaptureException(CaptureErrorCode.Device,"Cannot copy photo pixels")
    try {
        val provider=CGDataProviderCreateWithCFData(data) ?: throw CaptureException(CaptureErrorCode.Device,"Cannot create photo image provider")
        try {
            val color=CGColorSpaceCreateDeviceRGB() ?: throw CaptureException(CaptureErrorCode.Device,"Cannot create photo color space")
            try {
                val image=CGImageCreate(frame.width.toULong(),frame.height.toULong(),8u,32u,(frame.width*4).toULong(),color,kCGBitmapByteOrder32Big or CGImageAlphaInfo.kCGImageAlphaLast.value,provider,null,false,CGColorRenderingIntent.kCGRenderingIntentDefault)
                    ?: throw CaptureException(CaptureErrorCode.Device,"Cannot create photo image")
                try {
                    val encoded=CFDataCreateMutable(kCFAllocatorDefault,0) ?: throw CaptureException(CaptureErrorCode.Device,"Cannot allocate JPEG output")
                    try {
                        val type=CFStringCreateWithCString(kCFAllocatorDefault,"public.jpeg",kCFStringEncodingUTF8) ?: throw CaptureException(CaptureErrorCode.Device,"Cannot create JPEG type")
                        try {
                            val destination=CGImageDestinationCreateWithData(encoded,type,1u,null) ?: throw CaptureException(CaptureErrorCode.Unsupported,"JPEG encoder unavailable")
                            try {
                                CGImageDestinationAddImage(destination,image,null)
                                if(!CGImageDestinationFinalize(destination))throw CaptureException(CaptureErrorCode.Device,"JPEG encoder failed")
                                val count=CFDataGetLength(encoded);require(count in 1..32L*1024*1024)
                                return checkNotNull(CFDataGetBytePtr(encoded)).reinterpret<ByteVar>().readBytes(count.toInt())
                            } finally {CFRelease(destination)}
                        } finally {CFRelease(type)}
                    } finally {CFRelease(encoded)}
                } finally {CGImageRelease(image)}
            } finally {CGColorSpaceRelease(color)}
        } finally {CGDataProviderRelease(provider)}
    } finally {CFRelease(data)}
}
internal fun cfString(value:CFStringRef?):String=memScoped {
    requireNotNull(value)
    val bytes=CFStringGetMaximumSizeForEncoding(CFStringGetLength(value),kCFStringEncodingUTF8)+1
    require(bytes in 1..4096)
    val buffer=allocArray<ByteVar>(bytes.toInt())
    check(CFStringGetCString(value,buffer,bytes,kCFStringEncodingUTF8))
    buffer.toKString()
}
