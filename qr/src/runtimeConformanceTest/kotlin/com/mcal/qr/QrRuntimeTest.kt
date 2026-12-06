package com.mcal.qr

import kotlinx.coroutines.test.runTest
import kotlin.test.*

/** The same public factory and tests run on Native and in the browser. */
class QrRuntimeTest {
    @Test fun oneApiLoadsASharedFactoryWithoutSharingDecoderLifetimes() = runTest {
        val runtime = QrRuntime.open()
        val first = runtime.create()
        try {
            runtime.create().use { second ->
                val image = second.encodeText("second").raster(5)
                assertEquals("second", second.decodeLuma(image.width, image.height, image.pixels).single().textOrNull())
            }
            runtime.close(); runtime.close()
            assertFailsWith<IllegalStateException> { runtime.create() }
            val image = first.encodeText("after factory close").raster(5)
            assertEquals("after factory close", first.decodeLuma(image.width, image.height, image.pixels).single().textOrNull())
        } finally { first.close(); runtime.close() }
    }

    @Test fun oneApiEncodesAndRecognizesTextBinaryAndPaddedPixels() = runTest {
        QrCodec.open().use { codec ->
            verifyQrTextAndBinary(codec)
            verifyQrPixelsAndReuse(codec)
            verifyMultipleQrCodes(codec)
        }
    }

    @Test fun independentlyOwnedCodecsAndTheirResultsSurviveSiblingDisposal() = runTest {
        QrCodec.open().use { first ->
            val saved = first.encodeText("first").raster(5).let {
                first.decodeLuma(it.width, it.height, it.pixels).single()
            }
            QrCodec.open().use(::verifyQrFailures)
            val next = first.encodeText("next").raster(5)
            assertEquals("next", first.decodeLuma(next.width, next.height, next.pixels).single().textOrNull())
            assertEquals("first", saved.textOrNull())
        }
    }
}
