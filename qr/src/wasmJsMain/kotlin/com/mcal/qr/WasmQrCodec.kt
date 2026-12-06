@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.qr

import kotlin.js.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import org.khronos.webgl.*

/** Rust CPU codec for browsers and Node. Package the matching qr resources beside the application. */
public class WasmQrCodec private constructor(private var bridge: QrBridge?) : QrCodec {
    private fun alive(): QrBridge = checkNotNull(bridge) { "QR codec is closed" }
    override fun encodeText(text: String, correction: QrErrorCorrection): QrCode = encode(text.encodeToByteArray(throwOnInvalidSequence = true), 0, correction)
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
            val value = result.values[index]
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
            val module = importQrModule(resolveModuleUrl(moduleUrl)).await()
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
private external interface QrStatus : JsAny { val status: Int; val message: String }
private external interface QrEncoded : QrStatus { val size: Int; val modules: Int8Array }
private external interface QrFound : JsAny { val payload: Int8Array; val corners: Int32Array }
private external interface QrDecoded : QrStatus { val values: JsArray<QrFound> }
private external interface QrBridge : JsAny {
    fun encode(bytes: Int8Array, mode: Int, correction: Int): QrEncoded
    fun decode(width: Int, height: Int, stride: Int, channels: Int, pixels: Int8Array): QrDecoded
    fun close(): QrStatus
}
private external interface QrModule : JsAny { fun openQr(wasmUrl: String?): Promise<QrBridge> }
private fun importQrModule(url: String): Promise<QrModule> = js("(url) => import(/* webpackIgnore: true */ url)")
private fun resolveModuleUrl(path: String): String = js("(path) => new URL(path, globalThis.document?.baseURI || globalThis.location?.href || 'file:///').href")
private fun closeLate(pending: Promise<QrBridge>): Unit = js("(pending) => { pending.then(value => value.close(), () => {}).catch(() => {}); }")
