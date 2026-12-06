package com.mcal.qr

import kotlin.test.*

internal fun verifyQrTextAndBinary(codec: QrCodec) {
    val text = "TeleMesh — Привет 🌍, Ελληνικά, עברית"
    for (correction in QrErrorCorrection.entries) {
        val code = codec.encodeText(text, correction)
        val image = code.raster(5)
        val result = codec.decodeLuma(image.width, image.height, image.pixels).single()
        assertEquals(text, result.textOrNull())
        assertEquals(4, result.corners.size)
        assertTrue(result.corners.all { it.x in 0 until image.width && it.y in 0 until image.height })
    }
    val bytes = byteArrayOf(0, 1, -1, -128, 42)
    val image = codec.encodeBytes(bytes).raster(5)
    val result = codec.decodeLuma(image.width, image.height, image.pixels).single()
    assertContentEquals(bytes, result.payload)
    assertNull(result.textOrNull())
    assertEquals(21, codec.encodeText("").size)
}

internal fun verifyQrPixelsAndReuse(codec: QrCodec) {
    val image = codec.encodeText("first").raster(5)
    val stride = image.width * 4 + 8
    val rgba = ByteArray(stride * image.height + 13) { 77 }
    for (y in 0 until image.height) for (x in 0 until image.width) {
        val target = y * stride + x * 4
        rgba[target] = image.pixels[y * image.width + x]
        rgba[target + 1] = rgba[target]; rgba[target + 2] = rgba[target]; rgba[target + 3] = -1
    }
    val original = rgba.copyOf()
    val first = codec.decodeRgba(image.width, image.height, rgba, stride).single()
    assertEquals("first", first.textOrNull())
    assertContentEquals(original, rgba)
    first.payload.fill(0)
    val second = codec.encodeText("second").raster(6)
    assertEquals("second", codec.decodeLuma(second.width, second.height, second.pixels).single().textOrNull())
    assertEquals("first", first.textOrNull())
    val white = ByteArray(image.width * image.height) { -1 }
    assertTrue(codec.decodeLuma(image.width, image.height, white).isEmpty())
    for (y in 0 until image.height) for (x in 0 until image.width) rgba[y * stride + x * 4 + 3] = 0
    assertTrue(codec.decodeRgba(image.width, image.height, rgba, stride).isEmpty())
    assertEquals("first", first.textOrNull())
}

internal fun verifyMultipleQrCodes(codec: QrCodec) {
    val left = codec.encodeText("left").raster(5)
    val right = codec.encodeText("right").raster(5)
    val width = left.width + right.width + 40
    val height = maxOf(left.height, right.height) + 20
    val pixels = ByteArray(width * height) { -1 }
    for ((image, offset) in listOf(left to 10, right to left.width + 30)) {
        for (y in 0 until image.height) image.pixels.copyInto(pixels, (y + 10) * width + offset, y * image.width, (y + 1) * image.width)
    }
    assertEquals(setOf("left", "right"), codec.decodeLuma(width, height, pixels).map { it.textOrNull() }.toSet())
}

internal fun verifyQrFailures(codec: QrCodec) {
    assertFailsWith<IllegalArgumentException> { codec.decodeLuma(0, 1, byteArrayOf(0)) }
    assertFailsWith<IllegalArgumentException> { codec.decodeLuma(Int.MAX_VALUE, Int.MAX_VALUE, byteArrayOf(0)) }
    assertFailsWith<IllegalArgumentException> { codec.decodeLuma(4, 4, ByteArray(16), 3) }
    assertFailsWith<IllegalArgumentException> { codec.decodeRgba(4, 4, ByteArray(63)) }
    assertFailsWith<IllegalArgumentException> { codec.decodeRgba(1, 2, ByteArray(8), Int.MAX_VALUE) }
    assertFailsWith<IllegalArgumentException> { codec.encodeBytes(ByteArray(QrLimits.MAX_BINARY_BYTES + 1)) }
    assertFailsWith<IllegalArgumentException> { codec.encodeText("x".repeat(QrLimits.MAX_TEXT_BYTES + 1)) }
    assertFailsWith<CharacterCodingException> { codec.encodeText("\uD800") }
    val failure = assertFailsWith<QrException> { codec.encodeText("x".repeat(4000)) }
    assertEquals(-6, failure.status)
    val image = codec.encodeText("recovered").raster(5)
    assertEquals("recovered", codec.decodeLuma(image.width, image.height, image.pixels).single().textOrNull())
    codec.close(); codec.close()
    assertFailsWith<IllegalStateException> { codec.encodeText("closed") }
}
