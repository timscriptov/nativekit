package com.mcal.nativekit.gradle

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Synthetic inspector input only; this does not contain executable backend code. */
internal fun syntheticAndroidElf(cpp: Boolean = false, machine: Int = 183): ByteArray {
    val bytes=ByteArray(512);val b=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    bytes[0]=127;bytes[1]=69;bytes[2]=76;bytes[3]=70;bytes[4]=2;bytes[5]=1
    b.putShort(16,3);b.putShort(18,machine.toShort());b.putLong(32,64);b.putShort(54,56);b.putShort(56,2)
    b.putInt(64,1);b.putLong(64+32,512);b.putLong(64+48,16384)
    b.putInt(120,2);b.putLong(120+8,200);b.putLong(120+16,200);b.putLong(120+32,64)
    b.putLong(200,5);b.putLong(208,300);b.putLong(216,10);b.putLong(224,64)
    b.putLong(232,1);b.putLong(240,1)
    val name=(if(cpp)"libc++_shared.so" else "libc.so").toByteArray();name.copyInto(bytes,301)
    return bytes
}
