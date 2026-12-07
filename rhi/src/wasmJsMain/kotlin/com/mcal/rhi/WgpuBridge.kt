@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.rhi

import kotlin.js.*
import org.khronos.webgl.*

internal external interface WgpuReply : JsAny {
    val status: Int
    val message: String
    val frame: Int
    val closed: Boolean
    val bridge: WgpuBridge?
    val capabilities: WgpuCapabilitiesValue?
    val pixels: Int8Array
}
internal external interface WgpuCapabilitiesValue : JsAny {
    val backend: Int
    val renderer: String
    val hardwareAccelerated: JsBoolean?
    val maxTextureSize: Int
}
internal external interface WgpuReadOperation : JsAny {
    val promise: Promise<WgpuReply>
    fun cancel()
}
internal external interface WgpuBridge : JsAny {
    fun info(): WgpuReply
    fun resize(width: Int, height: Int, scale: Float): WgpuReply
    fun upload(low: Int, high: Int, width: Int, height: Int, mask: Boolean, pixels: Int8Array): WgpuReply
    fun removeImage(low: Int, high: Int): WgpuReply
    fun render(clear: Int, floats: Float32Array, integers: Int32Array): WgpuReply
    fun readPixels(): WgpuReadOperation
    fun close(): WgpuReply
}
internal external interface WgpuModule : JsAny {
    val abiVersion: Int
    fun openRenderer(canvasId: String?, width: Int, height: Int, scale: Float, backend: Int, software: Boolean): Promise<WgpuReply>
}
internal fun importWgpuModule(): Promise<WgpuModule> = js("""{
    return import(/* webpackIgnore: true */ new URL('nativekit/renderer/0.1.0-alpha.1/nativekit-renderer.mjs', document.baseURI).href);
}""")
internal fun closeLateWgpu(pending: Promise<WgpuReply>): Unit = js("""{
    pending.then(reply => reply.bridge?.close(), () => {}).catch(() => {});
}""")
internal fun checkWgpu(reply: WgpuReply): WgpuReply {
    if (reply.status != 0) throw WgpuException(reply.status, reply.message)
    return reply
}
