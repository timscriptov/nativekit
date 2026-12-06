@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.io

import kotlin.js.*
import kotlinx.coroutines.test.runTest
import org.w3c.files.Blob
import kotlin.test.*

private fun sampleBlob(): Blob = js("new Blob([new Uint8Array([0, 1, 128, 255, 4, 5])])")
class BrowserBlobTest {
    @Test fun realBlobRangesPreserveBinaryBytesAndHaveIndependentCursors() = runTest {
        BrowserFiles.openRead(sampleBlob()).use { input ->
            assertEquals(6L, input.size())
            val destination = ByteArray(5) { 99 }
            assertEquals(3, input.readAt(2, destination, 1, 3))
            assertContentEquals(byteArrayOf(99, -128, -1, 4, 99), destination)
            input.source(4, false).use { assertContentEquals(byteArrayOf(4, 5), it.readByteArray(2)) }
            input.source(1, false).use { assertContentEquals(byteArrayOf(1, -128, -1, 4, 5), it.readByteArray(5)) }
            assertEquals(-1, input.readAt(6, destination))
        }
    }
}
