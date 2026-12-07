package com.mcal.rhi

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** An owned snapshot of one frame, tightly packed premultiplied RGBA in top-to-bottom rows. */
public class WgpuSnapshot internal constructor(
    public val width: Int,
    public val height: Int,
    public val pixels: ByteArray,
)

/**
 * One GPU owner. Create, draw, resize, read and close on the same thread/event loop.
 * NativeKit supplies the platform driver. Browser initialization and readback suspend;
 * native initialization and readback run on the calling GPU owner thread.
 */
public class WgpuContext internal constructor(
    private val driver: WgpuDriver,
    private var width: Int,
    private var height: Int,
) : WgpuKernel {
    override val capabilities: WgpuCapabilities = driver.capabilities
    private fun alive() { if (driver.closed) throw WgpuException(-2, "wgpu context is closed") }

    override fun resize(width: Int, height: Int, scale: Float) {
        alive()
        require(width >= 0 && height >= 0 && scale.isFinite() && scale > 0f)
        driver.resize(width, height, scale)
        if (width > 0 && height > 0) { this.width = width; this.height = height }
    }

    override fun upload(image: ULong, width: Int, height: Int, pixels: ByteArray, mask: Boolean) {
        alive()
        require(image != 0uL && width > 0 && height > 0)
        val size = width.toLong() * height * if (mask) 1 else 4
        require(size == pixels.size.toLong()) { "Image dimensions do not match its pixels" }
        if (size > MAX_GPU_BYTES) throw WgpuResourceLimitException("Image exceeds 64 MiB")
        driver.upload(image, width, height, pixels, mask)
    }

    override fun removeImage(image: ULong) { alive(); driver.removeImage(image) }
    override fun render(clearColor: Int, quads: List<WgpuQuad>): WgpuFrame {
        alive(); require(quads.size <= 100_000)
        return driver.render(clearColor, quads)
    }

    /** Captures the current dimensions and frame before suspending; later resize cannot change it. */
    public suspend fun readSnapshot(): WgpuSnapshot {
        alive(); currentCoroutineContext().ensureActive()
        val capturedWidth = width; val capturedHeight = height
        val size = capturedWidth.toLong() * capturedHeight * 4
        if (size > MAX_GPU_BYTES) throw WgpuResourceLimitException("Snapshot exceeds 64 MiB")
        val pixels = driver.readPixels()
        currentCoroutineContext().ensureActive()
        check(pixels.size.toLong() == size) { "GPU snapshot dimensions changed during readback" }
        return WgpuSnapshot(capturedWidth, capturedHeight, pixels)
    }

    override fun close(): Unit = driver.close()

    public companion object {
        /** Creates an offscreen context; application window hosts use the same drawing API. */
        public suspend fun open(
            width: Int, height: Int, scale: Float = 1f,
            backend: WgpuBackend = WgpuBackend.Auto, software: Boolean = false,
        ): WgpuContext = createWgpuContext(width, height, scale) {
            platformWgpuDriver(width, height, scale, backend, software)
        }
    }
}

internal const val MAX_GPU_BYTES = 64L * 1024 * 1024
internal interface WgpuDriver : WgpuKernel {
    val closed: Boolean
    suspend fun readPixels(): ByteArray
}
internal expect suspend fun platformWgpuDriver(
    width: Int, height: Int, scale: Float, backend: WgpuBackend, software: Boolean,
): WgpuDriver

internal suspend fun createWgpuContext(
    width: Int, height: Int, scale: Float, open: suspend () -> WgpuDriver,
): WgpuContext {
    require(width > 0 && height > 0 && scale.isFinite() && scale > 0f)
    currentCoroutineContext().ensureActive()
    val driver = try { open() }
    catch (error: CancellationException) { throw error }
    catch (error: WgpuException) { throw error }
    catch (error: Throwable) { throw WgpuException(-1, error.message ?: "Cannot open GPU context", error) }
    try {
        currentCoroutineContext().ensureActive()
        return WgpuContext(driver, width, height)
    } catch (error: Throwable) {
        try { driver.close() } catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
        throw error
    }
}
