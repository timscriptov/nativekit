@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.io

import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.posix.*
import kotlin.test.*

class NativeFilesTest {
    @Test fun unicodePathsAndSparseOffsetsBeyondFourGiBRoundTripWithoutBufferingTheFile() = runBlocking<Unit> {
        val directory = getenv("TMPDIR")?.toKString() ?: "/tmp"
        val path = "$directory/nativekit-io-${getpid()}-данные.bin"
        val position = 4L * 1024 * 1024 * 1024 + 123
        try {
            NativeFiles.openWrite(path).use { output ->
                output.writeAt(position, byteArrayOf(1, -2, 3, -4))
                assertEquals(position + 4, output.size())
                output.flush()
            }
            NativeFiles.openRead(path).use { input ->
                val value = ByteArray(6) { 99 }
                assertEquals(6, input.readAt(position - 2, value))
                assertContentEquals(byteArrayOf(0, 0, 1, -2, 3, -4), value)
                assertEquals(position + 4, input.size())
                assertEquals(-1, input.readAt(position + 4, value))
            }
            NativeFiles.openWrite(path, FileWriteMode.OpenExisting).use { output -> output.resize(16); assertEquals(16L, output.size()) }
            NativeFiles.openRead(path).use { input -> assertEquals(16L, input.size()) }
        } finally { remove(path) }
    }
    @Test fun closeIsTerminalAndConcurrentReadersKeepIndependentOffsets() = runBlocking<Unit> {
        val directory = getenv("TMPDIR")?.toKString() ?: "/tmp"
        val path = "$directory/nativekit-io-${getpid()}-readers.bin"
        try {
            NativeFiles.openWrite(path).use { output -> output.writeAt(0, ByteArray(256) { it.toByte() }) }
            val input = NativeFiles.openRead(path)
            input.use {
                coroutineScope {
                    List(8) { worker -> async(Dispatchers.Default) {
                        repeat(20) { index ->
                            val offset = (worker * 20 + index).toLong()
                            val byte = ByteArray(1)
                            assertEquals(1, input.readAt(offset, byte))
                            assertEquals(offset.toInt(), byte[0].toInt() and 255)
                        }
                    } }.awaitAll()
                }
            }
            input.close()
            assertFailsWith<IllegalStateException> { input.readAt(0, ByteArray(1)) }
        } finally { remove(path) }
    }
}
