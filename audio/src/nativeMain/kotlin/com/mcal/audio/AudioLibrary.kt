@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.audio
import kotlinx.cinterop.COpaquePointer
internal interface AudioLibrary { fun symbol(name: String): COpaquePointer; fun close() }
internal expect fun openAudioLibrary(): AudioLibrary
