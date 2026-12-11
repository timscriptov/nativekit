@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.webrtc
import kotlinx.cinterop.COpaquePointer
internal interface WebRtcLibrary {fun symbol(name: String): COpaquePointer}
/** The native executor lives for the process lifetime; unloading its code while threads exit is unsafe. */
internal expect fun webRtcLibrary(): WebRtcLibrary
