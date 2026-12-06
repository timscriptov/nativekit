@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
package com.mcal.qr

import kotlinx.cinterop.*
import platform.posix.*
import kotlin.concurrent.atomics.AtomicInt
import kotlin.time.TimeSource
import kotlin.test.*

private fun codec(): NativeQrCodec = NativeQrCodec.open(getenv("NATIVEKIT_QR_LIBRARY")?.toKString())

class NativeQrCodecTest {
    @Test fun textAndBinaryRoundTrip() = codec().use(::verifyQrTextAndBinary)
    @Test fun paddedRgbaAndOwnedResultsSurviveReuse() = codec().use(::verifyQrPixelsAndReuse)
    @Test fun moreThanOneCodeCanBeRecognized() = codec().use(::verifyMultipleQrCodes)
    @Test fun malformedInputAndClosedCodecsFailCleanly() = codec().use(::verifyQrFailures)

    @Test fun concurrentWorkersAndDisposalKeepTheLibraryLoadedUntilCallsReturn() {
        val value = codec()
        val probes = List(3) { Probe(value, "worker-$it") }
        val refs = probes.map { StableRef.create(it) }
        memScoped {
            val threads = allocArray<pthread_tVar>(refs.size)
            var started = 0
            try {
                for (i in refs.indices) {
                    check(pthread_create(threads + i, null, staticCFunction<COpaquePointer?, COpaquePointer?> { pointer ->
                        val probe = checkNotNull(pointer).asStableRef<Probe>().get()
                        try {
                            repeat(8) {
                                val image = probe.codec.encodeText(probe.text).raster(4)
                                check(probe.codec.decodeLuma(image.width, image.height, image.pixels).single().textOrNull() == probe.text)
                                probe.completed++
                            }
                        } catch (e: Throwable) { probe.error = e.message ?: "Worker failed" }
                        null
                    }, refs[i].asCPointer()) == 0)
                    started++
                }
                for (i in 0 until started) check(pthread_join(threads[i], null) == 0)
                started = 0
                assertTrue(probes.all { it.error == null && it.completed == 8 }, probes.joinToString { it.error ?: "${it.completed}" })
                // Closing on a different worker must also be safe, including later idempotent close.
                check(pthread_create(threads, null, staticCFunction<COpaquePointer?, COpaquePointer?> { pointer ->
                    val probe = checkNotNull(pointer).asStableRef<Probe>().get()
                    try { probe.codec.close() } catch (e: Throwable) { probe.error = e.message }
                    null
                }, refs.first().asCPointer()) == 0)
                started = 1
                check(pthread_join(threads[0], null) == 0); started = 0
                assertNull(probes.first().error)
                assertFailsWith<IllegalStateException> { value.encodeText("after close") }
            } finally {
                for (i in 0 until started) pthread_join(threads[i], null)
                value.close()
                refs.forEach(StableRef<Probe>::dispose)
            }
        }
    }

    @Test fun closingWhileWorkersAreActiveCannotUnloadTheirFunctionPointers() {
        val value = codec()
        val race = ClosingRace(value)
        val reference = StableRef.create(race)
        memScoped {
            val threads = allocArray<pthread_tVar>(3)
            var started = 0
            try {
                repeat(3) { i ->
                    check(pthread_create(threads + i, null, staticCFunction<COpaquePointer?, COpaquePointer?> { pointer ->
                        val state = checkNotNull(pointer).asStableRef<ClosingRace>().get()
                        state.started.fetchAndAdd(1)
                        try {
                            while (state.stop.load() == 0) {
                                try {
                                    val image = state.codec.encodeText("race").raster(4)
                                    check(state.codec.decodeLuma(image.width, image.height, image.pixels).single().textOrNull() == "race")
                                } catch (e: IllegalStateException) {
                                    if (e.message == "QR codec is closed") break else throw e
                                }
                            }
                        } catch (_: Throwable) { state.failed.fetchAndAdd(1) }
                        null
                    }, reference.asCPointer()) == 0)
                    started++
                }
                val clock = TimeSource.Monotonic.markNow()
                while (race.started.load() != 3) { check(clock.elapsedNow().inWholeMilliseconds < 5000); usleep(1000u) }
                value.close()
            } finally {
                race.stop.store(1)
                for (i in 0 until started) check(pthread_join(threads[i], null) == 0)
                value.close()
                reference.dispose()
            }
        }
        assertEquals(0, race.failed.load())
        assertFailsWith<IllegalStateException> { value.encodeText("closed") }
    }
}
private class Probe(val codec: NativeQrCodec, val text: String) { var completed = 0; var error: String? = null }
private class ClosingRace(val codec: NativeQrCodec) { val started = AtomicInt(0); val stop = AtomicInt(0); val failed = AtomicInt(0) }
