@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.imageeditor

import com.mcal.text.TextRuntime
import kotlinx.coroutines.runBlocking
import kotlinx.cinterop.*
import platform.posix.*
import kotlin.test.*

private fun loadFont(path: String): ByteArray {
    val file = checkNotNull(fopen(path, "rb"))
    try {
        check(fseek(file, 0, SEEK_END) == 0)
        val length = ftell(file).toInt()
        rewind(file)
        return ByteArray(length).also { bytes ->
            bytes.usePinned { check(fread(it.addressOf(0), 1u, length.toULong(), file) == length.toULong()) }
        }
    } finally { fclose(file) }
}

class TextRasterizerTest {
    @Test fun layersUseShapingAndFitLongLabelsWithoutChangingEarlierExports() {
        val directory = checkNotNull(getenv("NATIVEKIT_FONT_DIRECTORY")).toKString()
        val fonts = listOf("Inter.ttf", "NotoSansArabic.ttf", "NotoSansHebrew.ttf", "JetBrainsMono-Regular.ttf")
            .map { loadFont("$directory/$it") }
        runBlocking { TextRuntime.open() }.use { runtime ->
            var owners = 0
            val rasterizer = TextRasterizer {
                owners++
                runtime.create(fonts)
            }
            val first = rasterizer.rasterize("Привет AV\nمرحبا שלום", 96, 0x8064c832.toInt())
            val snapshot = first.rgba.copyOf()
            assertTrue(first.height > 100)
            assertTrue(first.rgba.filterIndexed { index, _ -> index % 4 == 3 }.any { (it.toInt() and 255) > 0 })
            assertTrue(first.rgba.filterIndexed { index, _ -> index % 4 == 3 }.all { (it.toInt() and 255) <= 128 })
            val long = rasterizer.rasterize("W".repeat(512), 256, -1, "mono")
            assertTrue(long.width in 1900..2048)
            assertTrue(long.height in 1..2048)
            assertContentEquals(snapshot, first.rgba)
            val background = rasterizer.rasterize("hello", 96, 0xff000000.toInt(), background = true)
            assertEquals(0, background.rgba[3].toInt())
            assertEquals(255, background.rgba[((background.height / 2) * background.width) * 4 + 3].toInt() and 255)
            assertEquals(3, owners)
            assertFailsWith<IllegalArgumentException> { rasterizer.rasterize("line\n".repeat(8), 96, -1) }
            assertEquals(3, owners)
        }
    }
}
