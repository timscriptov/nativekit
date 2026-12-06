package com.mcal.qr

import kotlinx.coroutines.test.runTest
import kotlin.test.*

/** The same public factory and tests run on Native and in the browser. */
class QrRuntimeTest {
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
