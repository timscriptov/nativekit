@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.capture.apple

import com.mcal.capture.*
import kotlinx.cinterop.*
import platform.CoreMedia.*
import platform.CoreAudioTypes.*
import kotlin.math.*

internal data class CaptureAudioFormat(val rate:Double,val channels:Int,val bits:Int,val flags:UInt)
internal fun captureAudioFormat(sample:CMSampleBufferRef):CaptureAudioFormat {
    val description=CMSampleBufferGetFormatDescription(sample) ?: throw CaptureException(CaptureErrorCode.Device,"Audio sample has no format")
    val format=CMAudioFormatDescriptionGetStreamBasicDescription(description)?.pointed ?: throw CaptureException(CaptureErrorCode.Unsupported,"Audio stream format unavailable")
    if(format.mFormatID!=kAudioFormatLinearPCM||!format.mSampleRate.isFinite()||format.mSampleRate !in 8000.0..192000.0||format.mChannelsPerFrame !in 1u..8u||format.mBitsPerChannel !in setOf(16u,32u))
        throw CaptureException(CaptureErrorCode.Unsupported,"Capture microphone PCM format is unsupported")
    val floating=format.mFormatFlags and kAudioFormatFlagIsFloat!=0u
    if(floating&&format.mBitsPerChannel!=32u||!floating&&format.mFormatFlags and kAudioFormatFlagIsSignedInteger==0u)
        throw CaptureException(CaptureErrorCode.Unsupported,"Microphone sample representation is unsupported")
    return CaptureAudioFormat(format.mSampleRate,format.mChannelsPerFrame.toInt(),format.mBitsPerChannel.toInt(),format.mFormatFlags)
}
internal fun capturePeak(sample:CMSampleBufferRef,format:CaptureAudioFormat):Int {
    val block=CMSampleBufferGetDataBuffer(sample) ?: throw CaptureException(CaptureErrorCode.Device,"Audio sample has no data")
    val count=CMBlockBufferGetDataLength(block);require(count<=256uL*1024uL)
    val bytes=ByteArray(count.toInt())
    if(bytes.isEmpty())return 0
    bytes.usePinned { val status=CMBlockBufferCopyDataBytes(block,0u,count,it.addressOf(0));if(status!=0)throw CaptureFailure("copy microphone PCM",status) }
    val big=format.flags and kAudioFormatFlagIsBigEndian!=0u
    val floating=format.flags and kAudioFormatFlagIsFloat!=0u
    val step=format.bits/8
    require(bytes.size%step==0)
    var peak=0.0
    for(index in bytes.indices step step) {
        var bits=0u
        for(byte in 0 until step){val source=bytes[index+byte].toUInt()and 255u;val shift=(if(big)step-byte-1 else byte)*8;bits=bits or(source shl shift)}
        val sampleValue=if(floating&&step==4)Float.fromBits(bits.toInt()).toDouble()
            else if(step==2)bits.toShort().toDouble()/32768.0 else bits.toInt().toDouble()/2147483648.0
        if(sampleValue.isFinite())peak=maxOf(peak,abs(sampleValue))
    }
    return (peak.coerceIn(0.0,1.0)*100).roundToInt()
}
internal class CaptureWaveform {
    private var stride=50_000_000L
    private val bins=ArrayList<Int>()
    fun add(timestamp:Long,peak:Int) {
        require(timestamp>=0&&peak in 0..100)
        while(timestamp/stride>=1024) {
            val merged=ArrayList<Int>((bins.size+1)/2)
            for(index in bins.indices step 2)merged.add(maxOf(bins[index],bins.getOrElse(index+1){0}))
            bins.clear();bins.addAll(merged);stride*=2
        }
        val index=(timestamp/stride).toInt()
        while(bins.size<=index)bins.add(0)
        bins[index]=maxOf(bins[index],peak)
    }
    fun snapshot():List<Int> = bins.toList()
}
