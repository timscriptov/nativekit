@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.webrtc

import kotlin.js.*
import kotlin.test.assertTrue

private fun browserReady(): Boolean = js("globalThis.isSecureContext === true && typeof globalThis.RTCPeerConnection === 'function' && typeof globalThis.AudioContext === 'function' && typeof globalThis.HTMLCanvasElement?.prototype.captureStream === 'function'")
internal fun verifyWebRtcGateEnvironment() {
    assertTrue(browserReady(), "Real secure Chrome WebRTC/AudioContext/canvas capture required")
}
internal fun webRtcGateBackendMatches(backend: String): Boolean = backend == "RTCPeerConnection"
