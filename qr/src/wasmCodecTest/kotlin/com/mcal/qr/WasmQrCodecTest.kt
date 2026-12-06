@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.qr

import kotlin.js.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest

private fun moduleLocation(): String = js("() => globalThis.process.env.NATIVEKIT_QR_MODULE || ''")
private fun fixtureLocation(module: String): String = js("(module) => new URL('./delayed-open.mjs', module).href")
private external interface DelayedQrModule : JsAny { val opened: Int; val closed: Int; fun release() }
private fun fixtureModule(url: String): Promise<DelayedQrModule> = js("(url) => import(/* webpackIgnore: true */ url)")

class WasmQrCodecTest {
    @Test fun textAndBinaryRoundTrip() = runTest { WasmQrCodec.open(moduleLocation()).use(::verifyQrTextAndBinary) }
    @Test fun paddedRgbaAndOwnedResultsSurviveReuse() = runTest { WasmQrCodec.open(moduleLocation()).use(::verifyQrPixelsAndReuse) }
    @Test fun moreThanOneCodeCanBeRecognized() = runTest { WasmQrCodec.open(moduleLocation()).use(::verifyMultipleQrCodes) }
    @Test fun malformedInputAndClosedCodecsFailCleanly() = runTest { WasmQrCodec.open(moduleLocation()).use(::verifyQrFailures) }

    @Test fun factoriesShareCodeWithoutSharingDecoderMemory() = runTest {
        val runtime = WasmQrRuntime.load(moduleLocation())
        val first = runtime.create()
        val second = runtime.create()
        try {
            val left = first.encodeText("one").raster(5)
            val saved = first.decodeLuma(left.width, left.height, left.pixels).single()
            second.close()
            runtime.close()
            assertFailsWith<IllegalStateException> { runtime.create() }
            val right = first.encodeText("two").raster(5)
            assertEquals("two", first.decodeLuma(right.width, right.height, right.pixels).single().textOrNull())
            assertEquals("one", saved.textOrNull())
        } finally { first.close(); second.close(); runtime.close() }
    }

    @Test fun cancelledOpeningReleasesALateRealDecoder() = runTest {
        val url = fixtureLocation(moduleLocation())
        val fixture = fixtureModule(url).await()
        val opening = async(Dispatchers.Default) { WasmQrCodec.open(url) }
        withContext(Dispatchers.Default) { withTimeout(10_000) { while (fixture.opened == 0) delay(1) } }
        opening.cancelAndJoin()
        fixture.release()
        withContext(Dispatchers.Default) { withTimeout(10_000) { while (fixture.closed == 0) delay(1) } }
        assertTrue(opening.isCancelled)
        assertEquals(1, fixture.opened)
        assertEquals(1, fixture.closed)
    }
}
