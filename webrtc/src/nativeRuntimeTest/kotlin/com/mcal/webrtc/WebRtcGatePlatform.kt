@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.webrtc

import kotlinx.cinterop.toKString
import platform.posix.getenv
import kotlin.test.assertTrue

internal fun verifyWebRtcGateEnvironment() {
    assertTrue(!getenv("NATIVEKIT_WEBRTC_TEST_RUNTIME")?.toKString().isNullOrBlank(), "Fresh native runtime path must be supplied by the gate")
    assertTrue(getenv("NATIVEKIT_WEBRTC_TEST_RUNTIME_SHA256")?.toKString()?.length == 64, "Fresh native runtime SHA-256 must be supplied by the gate")
}
internal fun webRtcGateBackendMatches(backend: String): Boolean = backend.startsWith("webrtc-rs/")
