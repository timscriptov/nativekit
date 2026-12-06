package com.mcal.qr

import kotlin.test.*

class QrDataTest {
    @Test fun matricesAndRastersHaveIndependentStorage() {
        val source = ByteArray(21 * 21)
        source[0] = 1
        val code = QrCode(21, source)
        source[0] = 0
        assertTrue(code[0, 0])
        code.modules()[0] = 0
        assertTrue(code[0, 0])
        val raster = code.raster(2, 4)
        assertEquals(58, raster.width)
        assertEquals(58 * 58, raster.pixels.size)
        assertEquals((-1).toByte(), raster.pixels[0])
        assertEquals(0.toByte(), raster.pixels[8 * raster.width + 8])
        raster.pixels.fill(-1)
        assertTrue(code[0, 0])
        assertEquals(code, QrCode(21, code.modules()))
    }
    @Test fun invalidMatrixVersionsAndOversizedRasterCannotAllocate() {
        assertFailsWith<IllegalArgumentException> { QrCode(22, ByteArray(22 * 22)) }
        assertFailsWith<IllegalArgumentException> { QrCode(21, ByteArray(3)) }
        assertFailsWith<IllegalArgumentException> { QrCode(21, ByteArray(21 * 21) { 2 }) }
        val code = QrCode(21, ByteArray(21 * 21))
        assertFailsWith<IllegalArgumentException> { code.raster(Int.MAX_VALUE, Int.MAX_VALUE) }
        assertFailsWith<IllegalArgumentException> { code.raster(0) }
        assertFailsWith<IllegalArgumentException> { code.raster(1, -1) }
    }
    @Test fun detectionCopiesBinaryPayloadAndDoesNotReplaceInvalidUtf8() {
        val bytes = byteArrayOf(0, -1, 127)
        val points = MutableList(4) { QrPoint(it, it) }
        val result = QrDetection(bytes, points)
        bytes.fill(0); points[0] = QrPoint(99, 99)
        assertContentEquals(byteArrayOf(0, -1, 127), result.payload)
        result.payload.fill(0)
        assertContentEquals(byteArrayOf(0, -1, 127), result.payload)
        assertEquals(QrPoint(0, 0), result.corners[0])
        assertNull(result.textOrNull())
    }
}
