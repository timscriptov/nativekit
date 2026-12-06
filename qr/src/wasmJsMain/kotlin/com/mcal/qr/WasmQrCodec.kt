@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.qr

import kotlin.js.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import org.khronos.webgl.*

/** Rust CPU codec for browsers and Node. Package the matching qr resources beside the application. */
internal class WasmQrCodec internal constructor(private var bridge: QrBridge?) : QrCodec {
    private fun alive(): QrBridge = checkNotNull(bridge) { "QR codec is closed" }
    override fun encodeText(text: String, correction: QrErrorCorrection): QrCode = encode(qrTextBytes(text), 0, correction)
    override fun encodeBytes(bytes: ByteArray, correction: QrErrorCorrection): QrCode = encode(bytes, 1, correction)
    private fun encode(bytes: ByteArray, mode: Int, correction: QrErrorCorrection): QrCode {
        val calls = alive()
        require(bytes.size <= if (mode == 0) QrLimits.MAX_TEXT_BYTES else QrLimits.MAX_BINARY_BYTES) { "QR payload is too large" }
        val result = calls.encode(bytes.toInt8Array(), mode, correction.ordinal)
        checkStatus(result)
        return QrCode(result.size, result.modules.toByteArray())
    }
    override fun decodeLuma(width: Int, height: Int, pixels: ByteArray, rowStride: Int): List<QrDetection> = decode(width, height, pixels, rowStride, 1)
    override fun decodeRgba(width: Int, height: Int, pixels: ByteArray, rowStride: Int): List<QrDetection> = decode(width, height, pixels, rowStride, 4)
    private fun decode(width: Int, height: Int, pixels: ByteArray, rowStride: Int, channels: Int): List<QrDetection> {
        val calls = alive()
        val length = qrImageBytes(width, height, rowStride, channels, pixels.size)
        val result = calls.decode(width, height, rowStride, channels, (if (length == pixels.size) pixels else pixels.copyOf(length)).toInt8Array())
        checkStatus(result)
        check(result.values.length <= QrLimits.MAX_CODES) { "Invalid QR result count" }
        return List(result.values.length) { index ->
            val value = checkNotNull(result.values[index]) { "Missing QR result from runtime" }
            val points = value.corners.toIntArray()
            check(points.size == 8 && value.payload.length <= QrLimits.MAX_TEXT_BYTES) { "Invalid QR result from runtime" }
            QrDetection(value.payload.toByteArray(), List(4) { QrPoint(points[it * 2], points[it * 2 + 1]) })
        }
    }
    override fun close() {
        val calls = bridge ?: return
        val result = calls.close()
        bridge = null
        checkStatus(result)
    }
    public companion object {
        /** moduleUrl is an application asset URL, never a URL read from a scanned code. */
        public suspend fun open(moduleUrl: String = "nativekit/qr/nativekit-qr.mjs", wasmUrl: String? = null): WasmQrCodec {
            require(moduleUrl.isNotBlank())
            val module = importQrModule(moduleUrl).await()
            val pending = module.openQr(wasmUrl)
            val opened = try { pending.await() }
            catch (e: CancellationException) {
                // Import/instantiation cannot be aborted, but a late decoder must not outlive its owner.
                closeLate(pending)
                throw e
            }
            return WasmQrCodec(opened)
        }
    }
}

private fun checkStatus(value: QrStatus) { if (value.status != 0) throw QrException(value.status, value.message) }
internal external interface QrStatus : JsAny { val status: Int; val message: String }
internal external interface QrEncoded : QrStatus { val size: Int; val modules: Int8Array }
internal external interface QrFound : JsAny { val payload: Int8Array; val corners: Int32Array }
internal external interface QrDecoded : QrStatus { val values: JsArray<QrFound> }
internal external interface QrBridge : JsAny {
    fun encode(bytes: Int8Array, mode: Int, correction: Int): QrEncoded
    fun decode(width: Int, height: Int, stride: Int, channels: Int, pixels: Int8Array): QrDecoded
    fun close(): QrStatus
}
private external interface QrModule : JsAny {
    fun openQr(wasmUrl: String?): Promise<QrBridge>
    fun loadQrRuntime(wasmUrl: String?): Promise<QrRuntimeBridge>
}
private external interface QrRuntimeBridge : JsAny { fun createCodec(): QrBridge }
private fun importQrModule(path: String): Promise<QrModule> = js("""{
    return (async () => {
        let base = globalThis.document?.baseURI || globalThis.location?.href;
        if (!base && globalThis.process?.versions?.node) {
            const {pathToFileURL} = await import(/* webpackIgnore: true */ 'node:url');
            base = pathToFileURL(globalThis.process.cwd() + '/').href;
        }
        return import(/* webpackIgnore: true */ new URL(path, base || 'file:///').href);
    })();
}""")
private fun closeLate(pending: Promise<QrBridge>): Unit = js("{ pending.then(value => value.close(), () => {}).catch(() => {}); }")

/** Compiled code only. Share a factory; keep a separate decoder for each camera/session. */
internal class WasmQrRuntime private constructor(private var runtime: QrRuntimeBridge?) : QrCodecFactory, AutoCloseable {
    override fun create(): WasmQrCodec = WasmQrCodec(checkNotNull(runtime) { "QR runtime is closed" }.createCodec())
    /** Existing codecs own their instances and remain valid. No new codecs can be created. */
    override fun close() { runtime = null }
    public companion object {
        public suspend fun load(moduleUrl: String = "nativekit/qr/nativekit-qr.mjs", wasmUrl: String? = null): WasmQrRuntime {
            require(moduleUrl.isNotBlank())
            val module = importQrModule(moduleUrl).await()
            return WasmQrRuntime(module.loadQrRuntime(wasmUrl).await())
        }
    }
}
