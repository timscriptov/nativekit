package com.mcal.rhi

/** No dispatcher switch: native GPU creation and destruction must stay on their owner thread. */
internal actual suspend fun platformWgpuDriver(
    width: Int, height: Int, scale: Float, backend: WgpuBackend, software: Boolean,
): WgpuDriver {
    if (backend == WgpuBackend.WebGPU) throw WgpuException(-6, "WebGPU requires a browser")
    return NativeWgpuDriver(NativeWgpuContext.open(width, height, scale, backend = backend, software = software))
}

private class NativeWgpuDriver(private val context: NativeWgpuContext) : WgpuDriver, WgpuKernel by context {
    override var closed: Boolean = false
        private set
    override suspend fun readPixels(): ByteArray = context.readPixels()
    override fun close() {
        if (closed) return
        try { context.close(); closed = true }
        catch (error: Throwable) {
            // Wrong-thread destruction leaves the native owner and its library alive.
            if (error !is WgpuException || error.status != -3) closed = true
            throw error
        }
    }
}
