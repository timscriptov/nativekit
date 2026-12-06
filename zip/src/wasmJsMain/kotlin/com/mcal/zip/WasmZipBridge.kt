@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.zip

import kotlin.js.*
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.*
import kotlin.coroutines.CoroutineContext
import org.khronos.webgl.Int8Array
import org.w3c.files.Blob
import com.mcal.io.*
import org.khronos.webgl.*

internal external interface ZipReply : JsAny {
    val status: Int
    val message: String
    val handle: Int
    val entries: JsArray<ZipEntryValue>
    val bytes: Int8Array
    val chunks: JsArray<Int8Array>
    val verified: Boolean
    val flush: Boolean
}
internal external interface ZipEntryValue : JsAny {
    val index: Int
    val name: String
    val safeName: String?
    val kind: String
    val encrypted: Boolean
    val size: Double
    val compressedSize: Double
    val crc32: Double
    val compression: Int
}
internal external interface ZipBridge : JsAny {
    fun openBlob(blob: Blob, limits: JsArray<JsNumber>): Promise<ZipReply>
    fun openSource(size: Double, provider: ZipSourceProvider, limits: JsArray<JsNumber>): Promise<ZipReply>
    fun openOutput(limits: JsArray<JsNumber>): Promise<ZipReply>
    fun openEntry(handle: Int, index: Int): Promise<ZipReply>
    fun read(handle: Int, maximum: Int): Promise<ZipReply>
    fun start(handle: Int, name: String, kind: Int): Promise<ZipReply>
    fun write(handle: Int, bytes: Int8Array): Promise<ZipReply>
    fun finish(handle: Int): Promise<ZipReply>
    fun closeReader(handle: Int): Promise<ZipReply>
    fun closeEntry(handle: Int): Promise<ZipReply>
    fun closeOutput(handle: Int): Promise<ZipReply>
    fun close(): Promise<ZipReply>
}
internal external interface ZipModule : JsAny { fun openZipRuntime(wasmUrl: String?, workerUrl: String?): Promise<ZipBridge> }
internal fun importZipModule(url: String): Promise<ZipModule> = js("import(/* webpackIgnore: true */ url)")
internal fun zipModuleUrl(path: String): String = js("new URL(path, globalThis.document?.baseURI || globalThis.location?.href || 'file:///').href")
internal fun closeLateZip(pending: Promise<ZipBridge>): Unit = js("{ pending.then(runtime => runtime.close(), () => {}).catch(() => {}); }")
internal fun checkZip(reply: ZipReply, cause: Throwable? = null) { if (reply.status != 0) throw (cause ?: ZipException(reply.status, reply.message)) }
/** Await settlement before unlocking the runtime, even if its caller was cancelled. */
internal suspend fun zipReply(pending: Promise<ZipReply>): ZipReply = withContext(NonCancellable) { pending.await() }
internal fun ZipLimits.browserValues(): JsArray<JsNumber> {
    val maximum = ZipLimits()
    require(entries <= maximum.entries && nameBytes <= maximum.nameBytes && retainedNameBytes <= maximum.retainedNameBytes &&
        metadataReadBytes <= maximum.metadataReadBytes && archiveBytes <= maximum.archiveBytes &&
        entryBytes <= maximum.entryBytes && totalBytes <= maximum.totalBytes) { "Browser ZIP limits may only lower the default limits" }
    return jsLimits(entries, nameBytes, retainedNameBytes, metadataReadBytes.toDouble(), archiveBytes.toDouble(), entryBytes.toDouble(), totalBytes.toDouble())
}
private fun jsLimits(entries: Int, nameBytes: Int, retained: Int, metadata: Double, archive: Double, entry: Double, total: Double): JsArray<JsNumber> =
    js("[entries, nameBytes, retained, metadata, archive, entry, total]")

internal external interface ZipSourceProvider : JsAny { fun read(position: Double, length: Int): Promise<Int8Array> }
private fun sourceProvider(read: (Double, Int) -> Promise<Int8Array>): ZipSourceProvider = js("({read})")
private fun sourceError(message: String): JsAny = js("new Error(message)")

internal class WasmZipSourceBridge(val source: RandomAccessSource, val size: Long, var context: CoroutineContext) {
    var failure: Throwable? = null
    @OptIn(ExperimentalCoroutinesApi::class)
    val provider: ZipSourceProvider = sourceProvider { position, length ->
        // The operation owns the read job. Settle the JS promise explicitly even
        // when that job is cancelled; never throw a source failure into its parent.
        Promise { resolve, reject ->
            CoroutineScope(context).launch(start = CoroutineStart.ATOMIC) {
                try {
                    currentCoroutineContext().ensureActive()
                    require(position.isFinite() && position >= 0 && position == position.toLong().toDouble() && length in 1..65536)
                    val at = position.toLong(); require(at <= size && length.toLong() <= size - at)
                    val bytes = ByteArray(length); var done = 0
                    while (done < length) {
                        currentCoroutineContext().ensureActive()
                        val count = source.readAt(at + done, bytes, done, length - done)
                        if (count == -1) throw EndOfSourceException("ZIP input was truncated")
                        check(count in 1..(length - done)) { "Invalid ZIP source read count" }
                        done += count
                    }
                    resolve(bytes.toInt8Array())
                } catch (error: Throwable) {
                    failure = error
                    reject(sourceError(error.message ?: "ZIP source read failed"))
                }
            }
        }
    }
}
