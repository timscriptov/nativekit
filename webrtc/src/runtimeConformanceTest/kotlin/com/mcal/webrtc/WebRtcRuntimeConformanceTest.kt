@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.webrtc

import com.mcal.capture.VideoFrame
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

/** Opt-in real backend gate: all signaling stays between these two local public-API peers. */
class WebRtcRuntimeConformanceTest {
    @Test fun sdpIcePcmRgbaRestartAndJoinedClose() = runTest(timeout = 180.seconds) {
        sanitizedGate { withContext(Dispatchers.Default) {
            verifyWebRtcGateEnvironment()
            val backgroundFailure = MutableStateFlow<String?>(null)
            val owner = gateOwner(backgroundFailure)
            val runtime = openGateRuntime(owner, options())
            try {
                assertCapabilities(runtime)
                coroutineScope {
                    val pair = PairGate.open(runtime, this)
                    try {
                        val initialOffer = pair.negotiate()
                        pair.connected()
                        val sender = pair.sendMedia(this)
                        try {
                            val initial = pair.receiveMedia(0)
                            val retained = initial.rgba.copyOf()
                            val oldCandidates = pair.deliveredIce.value
                            val restartedOffer = pair.negotiate(restart = true)
                            assertTrue(iceUsername(initialOffer) != iceUsername(restartedOffer), "ICE restart must change credentials")
                            pair.connected()
                            pair.awaitMoreIce(oldCandidates)
                            pair.phase.value = 1
                            pair.receiveMedia(1)
                            assertContentEquals(retained, initial.rgba, "A retained decoded frame must remain owned")
                            assertTrue(pair.acceptedAudio.value > 0, "PCM ingress never accepted data")
                            assertTrue(pair.sentVideo.value > 0, "RGBA ingress never completed")
                            assertTrue(pair.deliveredIce.value > 0, "No real local ICE candidate was exchanged")
                            val statistics = pair.receiver.statistics()
                            Json.parseToJsonElement(statistics)
                            assertTrue(statistics.length > 2, "Connected receiver statistics are empty")
                        } finally {
                            withContext(NonCancellable) { sender.cancelAndJoin() }
                        }
                        val afterCancel = pair.sentVideo.value
                        delay(100)
                        assertEquals(afterCancel, pair.sentVideo.value, "Joined producer wrote after cancellation")
                        pair.closeAndJoin()
                        pair.sender.closeAndJoin(); pair.receiver.closeAndJoin()
                        assertClosed(pair.sender)
                        assertClosed(pair.receiver)
                    } finally { withContext(NonCancellable) { pair.closeAndJoin() } }
                    // maximumPeers=2 makes this a real disposal/budget check on the same runtime.
                    val reopened = PairGate.open(runtime, this)
                    try { reopened.negotiate(); reopened.connected() }
                    finally { withContext(NonCancellable) { reopened.closeAndJoin() } }
                }
            } finally {
                withContext(NonCancellable) { try { runtime.closeAndJoin(); runtime.closeAndJoin() } finally { owner.cancel(); owner.coroutineContext[Job]!!.join(); assertNull(backgroundFailure.value, "Owner background failure") } }
            }
        } }
    }

    @Test fun parentCancellationStopsLiveMediaAndFreshRuntimeReopens() = runTest(timeout = 180.seconds) {
        sanitizedGate { withContext(Dispatchers.Default) {
            verifyWebRtcGateEnvironment()
            val backgroundFailure = MutableStateFlow<String?>(null)
            val owner = gateOwner(backgroundFailure)
            val runtime = openGateRuntime(owner, options())
            try {
                assertCapabilities(runtime)
                coroutineScope {
                    val pair = PairGate.open(runtime, this)
                    try {
                        pair.negotiate(); pair.connected()
                        val sender = pair.sendMedia(owner)
                        pair.receiveMedia(0)
                        assertTrue(sender.isActive, "Producer stopped before owner cancellation")
                        pair.stopSignaling()
                        owner.cancel(); withTimeout(20_000) { owner.coroutineContext[Job]!!.join() }
                        sender.join(); assertTrue(sender.isCancelled, "Owner cancellation did not retire the media producer")
                        val sent = pair.sentVideo.value; delay(100); assertEquals(sent, pair.sentVideo.value)
                        assertClosed(pair.sender); assertClosed(pair.receiver)
                        assertEquals(WebRtcFailure.Closed, assertFailsWith<WebRtcException> { runtime.createPeer() }.kind)
                    } finally { withContext(NonCancellable) { pair.closeAndJoin() } }
                }
            } finally { withContext(NonCancellable) { runtime.closeAndJoin(); owner.cancel(); owner.coroutineContext[Job]!!.join(); assertNull(backgroundFailure.value, "Owner background failure") } }
            val freshOwner = gateOwner(backgroundFailure)
            val fresh = openGateRuntime(freshOwner, options())
            try {
                coroutineScope {
                    val pair = PairGate.open(fresh, this)
                    try {
                        pair.negotiate(); pair.connected(); val sender = pair.sendMedia(this)
                        try { pair.receiveMedia(0) } finally { withContext(NonCancellable) { sender.cancelAndJoin() } }
                    } finally { withContext(NonCancellable) { pair.closeAndJoin() } }
                }
            } finally { withContext(NonCancellable) { fresh.closeAndJoin(); freshOwner.cancel(); freshOwner.coroutineContext[Job]!!.join(); assertNull(backgroundFailure.value, "Fresh owner background failure") } }
        } }
    }

    @Test fun decodedReceiveModeCreatesReceiveOnlyOfferWithinBackendCodecs() = runTest(timeout = 90.seconds) {
        sanitizedGate { withContext(Dispatchers.Default) {
            verifyWebRtcGateEnvironment()
            val backgroundFailure = MutableStateFlow<String?>(null)
            val owner = gateOwner(backgroundFailure)
            val runtime = openGateRuntime(owner, options())
            var peer: WebRtcPeer? = null
            try {
                assertTrue(webRtcGateBackendMatches(runtime.capabilities.backend), "Gate selected the wrong backend")
                val capabilities = runtime.capabilities
                assertContains(capabilities.receiveModes, WebRtcReceiveMode.Decoded, "Decoded receive mode must be advertised")
                assertContains(capabilities.decodedCodecs, WebRtcCodec.Opus, "Decoded audio codec must be advertised")
                val advertisedVideo = capabilities.decodedCodecs.intersect(setOf(WebRtcCodec.VP8, WebRtcCodec.H264))
                if (capabilities.backend == "RTCPeerConnection") {
                    assertTrue(advertisedVideo.containsAll(setOf(WebRtcCodec.VP8, WebRtcCodec.H264)), "Browser decoded backend should advertise VP8 and H264")
                } else {
                    assertEquals(setOf(WebRtcCodec.H264), advertisedVideo, "Native decoded backend should advertise H264 video")
                }

                val decodedPeer = runtime.createPeer(WebRtcConfiguration(receiveMode = WebRtcReceiveMode.Decoded))
                peer = decodedPeer
                val offer = decodedPeer.createOffer()
                assertEquals(WebRtcDescriptionType.Offer, offer.type)
                val videoSection = mediaSection(offer.sdp, "video")
                assertTrue(videoSection.any { it == "a=recvonly" }, "Decoded offer must create a receive-only video transceiver without a local video track")
                val offeredVideo = videoCodecs(offer)
                assertTrue(offeredVideo.isNotEmpty(), "Decoded offer omitted active video codecs")
                assertTrue(offeredVideo.all { it in advertisedVideo }, "Offer advertised a video codec absent from backend decoded capabilities: $offeredVideo")
                assertEquals(advertisedVideo, offeredVideo, "Decoded offer should expose the backend's advertised video codecs")
            } finally {
                withContext(NonCancellable) {
                    try { peer?.closeAndJoin() } finally {
                        try { runtime.closeAndJoin() } finally {
                            owner.cancel(); owner.coroutineContext[Job]!!.join()
                            assertNull(backgroundFailure.value, "Owner background failure")
                        }
                    }
                }
            }
        } }
    }

    @Test fun rtpReceiveModePreservesOfferOrIsTypedUnavailable() = runTest(timeout = 90.seconds) {
        sanitizedGate { withContext(Dispatchers.Default) {
            verifyWebRtcGateEnvironment()
            val backgroundFailure = MutableStateFlow<String?>(null)
            val owner = gateOwner(backgroundFailure)
            val runtime = openGateRuntime(owner, options().copy(maximumPeers = 1))
            var peer: WebRtcPeer? = null
            try {
                assertTrue(webRtcGateBackendMatches(runtime.capabilities.backend), "Gate selected the wrong backend")
                if (WebRtcReceiveMode.Rtp in runtime.capabilities.receiveModes) {
                    assertTrue(runtime.capabilities.backend.startsWith("webrtc-rs/"), "Unexpected backend advertises RTP receive mode")
                    val rtpPeer = runtime.createPeer(WebRtcConfiguration(receiveMode = WebRtcReceiveMode.Rtp))
                    peer = rtpPeer
                    val track = rtpPeer.addEncodedTrack(WebRtcCodec.VP8)
                    assertEquals(WebRtcTrackKind.Video, track.kind)
                    assertTrue(track.local)
                    val offer = rtpPeer.createOffer()
                    assertEquals(WebRtcDescriptionType.Offer, offer.type)
                    assertContains(videoCodecNames(offer), "vp8", "RTP receive mode must not force a decoded H264-only offer")
                } else {
                    assertFalse(WebRtcReceiveMode.Rtp in runtime.capabilities.receiveModes)
                    assertEquals(
                        WebRtcFailure.Unavailable,
                        assertFailsWith<WebRtcException> {
                            runtime.createPeer(WebRtcConfiguration(receiveMode = WebRtcReceiveMode.Rtp))
                        }.kind,
                        "Browser RTP receive mode should fail with the typed unavailable error",
                    )
                    val defaultPeer = runtime.createPeer()
                    peer = defaultPeer
                    assertEquals(WebRtcDescriptionType.Offer, defaultPeer.createOffer().type, "Rejected RTP request must not consume peer capacity")
                }
            } finally {
                withContext(NonCancellable) {
                    try { peer?.closeAndJoin() } finally {
                        try { runtime.closeAndJoin() } finally {
                            owner.cancel(); owner.coroutineContext[Job]!!.join()
                            assertNull(backgroundFailure.value, "Owner background failure")
                        }
                    }
                }
            }
        } }
    }

    private fun options() = WebRtcRuntimeOptions(maximumPeers = 2, maximumTracksPerPeer = 4, eventCapacity = 256,
        operationTimeoutMillis = 20_000, maximumBufferBytes = 32 * 1024 * 1024)
    private fun assertCapabilities(runtime: WebRtcRuntime) {
        assertTrue(webRtcGateBackendMatches(runtime.capabilities.backend), "Gate selected the wrong backend")
        assertTrue(runtime.capabilities.pcmInput && runtime.capabilities.pcmOutput, "Real PCM ingress/egress required")
        assertTrue(runtime.capabilities.rgbaInput && runtime.capabilities.rgbaOutput, "Real RGBA ingress/egress required")
    }
    private suspend fun assertClosed(peer: WebRtcPeer) {
        assertEquals("closed", peer.state.value.connection)
        assertEquals(WebRtcFailure.Closed, assertFailsWith<WebRtcException> { peer.createOffer() }.kind)
    }
}

private fun iceUsername(description: WebRtcDescription): String = description.sdp.lineSequence()
    .firstOrNull { it.startsWith("a=ice-ufrag:") }?.substringAfter(':')?.trim()?.takeIf { it.isNotBlank() }
    ?: throw AssertionError("Offer omitted ICE credentials")

private fun mediaSection(sdp: String, kind: String): List<String> {
    val lines = sdp.lineSequence().map { it.trim() }.toList()
    val start = lines.indexOfFirst { it.startsWith("m=$kind ") }
    if (start < 0) return emptyList()
    val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("m=") } ?: lines.size
    return lines.subList(start, end)
}

private fun videoCodecNames(description: WebRtcDescription): Set<String> {
    val section = mediaSection(description.sdp, "video")
    if (section.isEmpty()) throw AssertionError("Offer omitted the video media section")
    val payloads = section.first().split(Regex("\\s+")).drop(3).toSet()
    val auxiliary = setOf("rtx", "red", "ulpfec", "flexfec-03")
    val primaryNames = section.mapNotNull { line ->
        if (!line.startsWith("a=rtpmap:")) return@mapNotNull null
        val mapping = line.removePrefix("a=rtpmap:").split(Regex("\\s+"), limit = 2)
        if (mapping.size != 2 || mapping[0] !in payloads) return@mapNotNull null
        val name = mapping[1].substringBefore('/').lowercase()
        name.takeUnless { it in auxiliary }
    }.toSet()
    if (primaryNames.isEmpty()) throw AssertionError("Offer omitted active video codec mappings")
    return primaryNames
}

private fun videoCodecs(description: WebRtcDescription): Set<WebRtcCodec> {
    val codecs = linkedSetOf<WebRtcCodec>()
    for (name in videoCodecNames(description)) {
        val codec = WebRtcCodec.entries.firstOrNull { it.mimeType.substringAfter('/').equals(name, ignoreCase = true) }
            ?: throw AssertionError("Offer included unsupported video codec: $name")
        if (codec == WebRtcCodec.Opus) throw AssertionError("Video offer included an audio codec")
        codecs += codec
    }
    return codecs
}

private class PairGate private constructor(val sender: WebRtcPeer, val receiver: WebRtcPeer, private val scope: CoroutineScope) {
    val phase = MutableStateFlow(0)
    val deliveredIce = MutableStateFlow(0)
    val acceptedAudio = MutableStateFlow(0)
    val sentVideo = MutableStateFlow(0)
    private val ready = CompletableDeferred<Unit>()
    private val senderIngress = Mutex()
    private val receiverIngress = Mutex()
    private val remoteAudio = CompletableDeferred<WebRtcTrack>()
    private val remoteVideo = CompletableDeferred<WebRtcTrack>()
    private lateinit var audio: WebRtcTrack
    private lateinit var video: WebRtcTrack
    private val signals = listOf(bridge(sender, receiver, receiverIngress), bridge(receiver, sender, senderIngress))
    private var closed = false

    private fun bridge(from: WebRtcPeer, to: WebRtcPeer, ingress: Mutex) = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        from.events.collect { event ->
            when (event) {
                is WebRtcEvent.Ice -> { ready.await(); ingress.withLock { to.addIceCandidate(event.candidate) }; if (event.candidate != null) deliveredIce.update { it + 1 } }
                is WebRtcEvent.Track -> if (from === receiver && !event.track.local) {
                    if (event.track.kind == WebRtcTrackKind.Audio) remoteAudio.complete(event.track) else remoteVideo.complete(event.track)
                }
                is WebRtcEvent.Failed -> throw AssertionError("Local peer event failure: ${event.error.kind}")
                else -> Unit
            }
        }
    }
    suspend fun negotiate(restart: Boolean = false): WebRtcDescription = deadline("SDP negotiation") {
        // Pause candidate delivery while both remote descriptions change, including ICE restarts.
        senderIngress.withLock { receiverIngress.withLock {
            if (restart) sender.restartIce()
            val offer = sender.createOffer(iceRestart = restart)
            assertEquals(WebRtcDescriptionType.Offer, offer.type)
            assertTrue(offer.sdp.contains("m=audio ") && offer.sdp.contains("m=video "), "Offer omitted an actual media section")
            assertTrue(offer.sdp.contains("opus/48000", ignoreCase = true), "Offer omitted Opus")
            val localOffer = sender.setLocalDescription(offer) ?: offer
            receiver.setRemoteDescription(localOffer)
            val answer = receiver.createAnswer(); assertEquals(WebRtcDescriptionType.Answer, answer.type)
            val localAnswer = receiver.setLocalDescription(answer) ?: answer
            sender.setRemoteDescription(localAnswer)
            ready.complete(Unit)
            offer
        } }
    }
    suspend fun awaitMoreIce(previous: Int) = deadline("restarted ICE candidate delivery") { deliveredIce.first { it > previous } }
    suspend fun connected() = deadline("ICE/DTLS connection") {
        for (peer in listOf(sender, receiver)) peer.state.first {
            assertNull(it.failure?.kind, "Local connection failed")
            it.connection == "connected" && it.ice in listOf("connected", "completed")
        }
    }
    fun sendMedia(scope: CoroutineScope): Job = scope.launch {
        assertTrue(sender.activate(), "Sender audio activation failed")
        assertTrue(receiver.activate(), "Receiver audio activation failed")
        var cursor = 0L; var iteration = 0L
        while (isActive) {
            val samples = FloatArray(960) { index -> (0.25 * sin(2 * PI * 440 * (cursor + index) / 48000.0)).toFloat() }
            if (sender.writeAudio(audio.id, samples, 1)) acceptedAudio.update { it + 1 }
            samples.fill(0f); cursor += 960
            if (iteration++ % 2 == 0L) {
                val frame = pattern(phase.value)
                sender.writeVideo(video.id, frame); sentVideo.update { it + 1 }
                frame.rgba.fill(0) // SDK ingress must have copied the caller's bytes.
            }
            delay(20)
        }
    }
    suspend fun receiveMedia(expectedPhase: Int): VideoFrame = deadline("decoded PCM/RGBA phase $expectedPhase") {
        val audioTrack = remoteAudio.await(); val videoTrack = remoteVideo.await()
        var nonSilent = 0; var previousTimestamp = -1L
        var matching: VideoFrame? = null
        while (nonSilent < 2 || matching == null) {
            receiver.readAudio(audioTrack.id)?.let { block ->
                assertTrue(block.channels in 1..2); assertEquals(48000, block.sampleRate)
                assertTrue(block.samples.isNotEmpty() && block.samples.size % block.channels == 0)
                assertTrue(block.samples.all { it.isFinite() }); assertTrue(block.droppedFrames >= 0)
                assertTrue(block.timestampNanos >= previousTimestamp, "PCM timestamps moved backwards")
                previousTimestamp = block.timestampNanos
                val rms = sqrt(block.samples.sumOf { it.toDouble() * it } / block.samples.size)
                if (rms > 0.02) nonSilent++
            }
            receiver.readVideo(videoTrack.id)?.let { frame ->
                assertEquals(64, frame.width); assertEquals(48, frame.height); assertEquals(64 * 48 * 4, frame.rgba.size)
                if (matches(frame, expectedPhase)) matching = frame
            }
            delay(10)
        }
        checkNotNull(matching)
    }
    private suspend fun <T> deadline(stage: String, block: suspend () -> T): T {
        try { return withTimeout(30_000) { block() } }
        catch (_: TimeoutCancellationException) {
            fun summary(peer: WebRtcPeer) = peer.state.value.let { "${it.connection}/${it.ice}/${it.gathering}/${it.signaling}" }
            throw AssertionError("Deadline: $stage; sender=${summary(sender)}, receiver=${summary(receiver)}, deliveredICE=${deliveredIce.value}, acceptedPCM=${acceptedAudio.value}, sentRGBA=${sentVideo.value}")
        }
    }
    suspend fun stopSignaling() { signals.forEach { it.cancel() }; signals.joinAll() }
    suspend fun closeAndJoin() {
        if (closed) return
        closed = true
        stopSignaling()
        try { sender.closeAndJoin() } finally { receiver.closeAndJoin() }
    }
    companion object {
        suspend fun open(runtime: WebRtcRuntime, scope: CoroutineScope): PairGate {
            val sender = runtime.createPeer(WebRtcConfiguration(iceServers = emptyList()))
            try {
                val receiver = runtime.createPeer(WebRtcConfiguration(iceServers = emptyList()))
                val gate = PairGate(sender, receiver, scope)
                try { gate.audio = sender.addAudioTrack(); gate.video = sender.addVideoTrack(WebRtcVideoOptions(64, 48, 25)); return gate }
                catch (error: Throwable) { withContext(NonCancellable) { gate.closeAndJoin() }; throw error }
            } catch (error: Throwable) { withContext(NonCancellable) { sender.closeAndJoin() }; throw error }
        }
    }
}

private fun pattern(phase: Int): VideoFrame {
    val data = ByteArray(64 * 48 * 4)
    for (y in 0 until 48) for (x in 0 until 64) {
        val channel = if (phase == 0) { if (x < 32) 0 else 2 } else { if (x < 32) 1 else 0 }
        val offset = (y * 64 + x) * 4
        for (c in 0..2) data[offset + c] = (if (c == channel) 220 else 20).toByte()
        data[offset + 3] = 255.toByte()
    }
    return VideoFrame(64, 48, data, phase.toLong())
}
private fun matches(frame: VideoFrame, phase: Int): Boolean {
    for ((x, expected) in if (phase == 0) listOf(16 to 0, 48 to 2) else listOf(16 to 1, 48 to 0)) {
        val totals = IntArray(4)
        for (y in 20 until 28) for (px in x - 4 until x + 4) for (c in 0..3)
            totals[c] += frame.rgba[(y * frame.width + px) * 4 + c].toInt() and 255
        if (totals[3] / 64 < 200 || (0..2).any { it != expected && totals[expected] / 64 < totals[it] / 64 + 70 }) return false
    }
    return true
}

// Never include a backend exception message/cause: it can contain SDP or ICE credentials.
private fun safeFailure(error: Throwable): String = if (error is WebRtcException) "WebRtcException(${error.kind})" else error::class.simpleName ?: "backend failure"
private fun gateOwner(failure: MutableStateFlow<String?>) = CoroutineScope(Dispatchers.Default + Job() + CoroutineExceptionHandler { _, error -> failure.value = safeFailure(error) })
private suspend fun sanitizedGate(block: suspend () -> Unit) {
    try { block() }
    catch (error: AssertionError) { throw error }
    catch (error: Throwable) { throw AssertionError("WebRTC public runtime gate failed: ${safeFailure(error)}; SDP/ICE/credentials omitted") }
}

private suspend fun openGateRuntime(owner: CoroutineScope, options: WebRtcRuntimeOptions): WebRtcRuntime {
    try { return WebRtcRuntime.open(owner, options) }
    catch (error: Throwable) { withContext(NonCancellable) { owner.cancel(); owner.coroutineContext[Job]!!.join() }; throw error }
}
