@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.rhi

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.khronos.webgl.*

internal actual suspend fun platformWgpuDriver(
    width: Int, height: Int, scale: Float, backend: WgpuBackend, software: Boolean,
): WgpuDriver = browserWgpuDriver(null, width, height, scale, backend, software)

/** For SDK window hosts which already own a canvas. Normal application code uses its window. */
public suspend fun WgpuContext.Companion.openForCanvas(
    canvasId: String, width: Int, height: Int, scale: Float = 1f,
    backend: WgpuBackend = WgpuBackend.Auto, software: Boolean = false,
): WgpuContext {
    require(canvasId.isNotBlank())
    return createWgpuContext(width, height, scale) { browserWgpuDriver(canvasId, width, height, scale, backend, software) }
}

private suspend fun browserWgpuDriver(
    canvasId: String?, width: Int, height: Int, scale: Float, backend: WgpuBackend, software: Boolean,
): WgpuDriver {
    if (backend !in listOf(WgpuBackend.Auto, WgpuBackend.WebGPU, WgpuBackend.WebGL2, WgpuBackend.Canvas2D)) {
        throw WgpuException(-6, "Browser GPU backend must be Auto, WebGPU, WebGL2 or Canvas2D")
    }
    val module = importWgpuModule().await()
    if (module.abiVersion != 1) throw WgpuException(-6, "Unsupported browser renderer bridge ABI")
    currentCoroutineContext().ensureActive()
    val pending = module.openRenderer(canvasId, width, height, scale, backend.id, software)
    val reply = try { pending.await() }
    catch (error: CancellationException) { closeLateWgpu(pending); throw error }
    val bridge = checkNotNull(checkWgpu(reply).bridge)
    try {
        currentCoroutineContext().ensureActive()
        val info = checkNotNull(checkWgpu(bridge.info()).capabilities)
        val selected = WgpuBackend.entries.first { it.id == info.backend }
        check(selected == WgpuBackend.WebGPU || selected == WgpuBackend.WebGL2 || selected == WgpuBackend.Canvas2D)
        check(info.maxTextureSize > 0)
        return BrowserWgpuDriver(bridge, WgpuCapabilities(selected, info.renderer,
            info.hardwareAccelerated?.toBoolean(), info.maxTextureSize))
    } catch (error: Throwable) {
        try { checkWgpu(bridge.close()) } catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
        throw error
    }
}

private class BrowserWgpuDriver(
    private var bridge: WgpuBridge?, override val capabilities: WgpuCapabilities,
) : WgpuDriver {
    override val closed: Boolean get() = bridge == null
    private fun alive(): WgpuBridge = bridge ?: throw WgpuException(-2, "GPU context is closed")
    override fun resize(width: Int, height: Int, scale: Float) { checkWgpu(alive().resize(width, height, scale)) }
    override fun upload(image: ULong, width: Int, height: Int, pixels: ByteArray, mask: Boolean) {
        checkWgpu(alive().upload(image.toInt(), (image shr 32).toInt(), width, height, mask, pixels.toInt8Array()))
    }
    override fun removeImage(image: ULong) { checkWgpu(alive().removeImage(image.toInt(), (image shr 32).toInt())) }
    override fun render(clearColor: Int, quads: List<WgpuQuad>): WgpuFrame {
        val values = Float32Array(quads.size * 20)
        val integers = Int32Array(quads.size * 3)
        quads.forEachIndexed { index, quad ->
            val offset = index * 20
            fun rect(position: Int, rect: Rect) {
                values[offset + position] = rect.x; values[offset + position + 1] = rect.y
                values[offset + position + 2] = rect.width; values[offset + position + 3] = rect.height
            }
            rect(0, quad.bounds)
            values[offset + 4] = (quad.color ushr 16 and 255) / 255f
            values[offset + 5] = (quad.color ushr 8 and 255) / 255f
            values[offset + 6] = (quad.color and 255) / 255f
            values[offset + 7] = (quad.color ushr 24) / 255f
            rect(8, quad.uv)
            values[offset + 12] = quad.radius; values[offset + 13] = quad.stroke
            values[offset + 14] = quad.brush.ordinal.toFloat(); values[offset + 15] = quad.rotation
            rect(16, quad.clip ?: Rect(0f, 0f, 0f, 0f))
            integers[index * 3] = quad.image.toInt(); integers[index * 3 + 1] = (quad.image shr 32).toInt()
            integers[index * 3 + 2] = if (quad.clip == null) 0 else 1
        }
        return when (val frame = checkWgpu(alive().render(clearColor, values, integers)).frame) {
            0 -> WgpuFrame.Presented
            1 -> WgpuFrame.Retry
            2 -> WgpuFrame.Suspended
            else -> throw WgpuException(-1, "Invalid GPU frame status: $frame")
        }
    }
    override suspend fun readPixels(): ByteArray {
        val operation = alive().readPixels()
        try { return checkWgpu(operation.promise.await()).pixels.toByteArray() }
        catch (error: CancellationException) { operation.cancel(); throw error }
    }
    override fun close() {
        val previous = bridge ?: return
        val result = previous.close()
        if (result.closed) bridge = null
        checkWgpu(result)
    }
}
