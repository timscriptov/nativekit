@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, com.mcal.io.BrowserStorageHostApi::class)
package com.mcal.io

import com.mcal.runtime.AsyncCloseable
import kotlin.js.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@RequiresOptIn("NativeKit system drivers use this OPFS ownership boundary; application code uses FileSystem")
public annotation class BrowserStorageHostApi

/** An origin-wide lease shared by SDK writers and deletions, including in other tabs. */
internal external interface BrowserFileLease : JsAny { fun release(): Promise<JsAny?> }
private external interface LeaseRequest : JsAny { val promise: Promise<BrowserFileLease>; fun cancel() }
private fun requestLease(name: String): LeaseRequest = js("""{
    const controller=new AbortController();let release,resolve,reject,cancelled=false;
    const promise=new Promise((yes,no)=>{resolve=yes;reject=no;});
    const done=navigator.locks.request(name,{signal:controller.signal},()=>new Promise(end=>{
        release=end;if(cancelled){end();return;}
        resolve({release(){end();return done.then(()=>null);}});
    })).catch(error=>{reject(error);});
    return {promise,cancel(){cancelled=true;controller.abort();release?.();}};
}""")
internal suspend fun acquireBrowserFileLease(name: String): BrowserFileLease {
    if (!browserFileLeasesAvailable()) throw StorageUnavailableException("Browser file ownership requires Web Locks")
    val pending = requestLease(name)
    try { return pending.promise.await() }
    catch (error: CancellationException) { pending.cancel(); throw error }
}
private fun browserFileLeasesAvailable(): Boolean = js("typeof navigator!=='undefined' && typeof navigator.locks?.request==='function'")
@BrowserStorageHostApi
public fun browserNewFileAvailable(): Boolean = js("typeof navigator!=='undefined' && typeof navigator.locks?.request==='function' && typeof navigator.storage?.getDirectory==='function'")

/**
 * A new file owned until commit. Closing without commit aborts its writer and removes its entry.
 * SDK writers/deletions coordinate through Web Locks; raw origin code bypassing them is outside
 * this protocol. OPFS handle comparison identifies a path, not an inode after remove/recreate.
 */
@BrowserStorageHostApi
public class BrowserNewFile internal constructor(
    private val directory: OpfsDirectory, private val name: String,
    private val handle: BrowserFileHandle, private val lease: BrowserFileLease,
) : AsyncCloseable {
    private val lock = Mutex()
    private var writer: BrowserSink? = null
    private var committed = false
    private var closed = false
    /** The writer stays private so the host cannot accidentally close it before commit. */
    public suspend fun writeAt(position: Long, bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Unit = lock.withLock {
        check(!closed && !committed) { "New file is closed for writing" }
        checkNotNull(writer).writeAt(position, bytes, offset, length)
    }
    internal suspend fun open() { writer = BrowserFiles.openWrite(handle) as BrowserSink }
    public suspend fun commit() = withContext(NonCancellable) {
        lock.withLock {
            check(!closed) { "New file is closed" }
            if (committed) return@withLock
            if (!sameEntry(directory, name, handle).await().toBoolean()) throw IoException("File destination is no longer available")
            checkNotNull(writer).close()
            if (!sameEntry(directory, name, handle).await().toBoolean()) throw IoException("File destination is no longer available")
            committed = true
        }
    }
    override suspend fun closeAndJoin() = withContext(NonCancellable) {
        lock.withLock {
            if (closed) return@withLock
            closed = true
            var failure: Throwable? = null
            suspend fun cleanup(action: suspend () -> Unit) {
                try { action() } catch (error: Throwable) {
                    val first = failure
                    if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
                }
            }
            if (!committed) {
                cleanup { writer?.abort() }
                cleanup { removeOwnedEntry(directory, name, handle).await() }
            }
            writer = null
            cleanup { lease.release().await() }
            failure?.let { throw it }
            Unit
        }
    }
}

@BrowserStorageHostApi
public suspend fun FileSystem.browserNewFile(path: String): BrowserNewFile = storageOperation("Create new file") {
    val (service,resolved)=resolveStorageView(this,path)
    val files = service as? BrowserFileSystem ?: throw StorageUnavailableException("File system is not OPFS application storage")
    files.newFile(resolved)
}
private fun sameEntry(directory: OpfsDirectory, name: String, handle: BrowserFileHandle): Promise<JsBoolean> = js("""(async()=>{
    try{return await (await directory.getFileHandle(name)).isSameEntry(handle);}
    catch(error){if(error.name==='NotFoundError'||error.name==='TypeMismatchError')return false;throw error;}
})()""")
private fun removeOwnedEntry(directory: OpfsDirectory, name: String, handle: BrowserFileHandle): Promise<JsAny?> = js("""(async()=>{
    try{if(await (await directory.getFileHandle(name)).isSameEntry(handle))await directory.removeEntry(name);}
    catch(error){if(error.name!=='NotFoundError'&&error.name!=='TypeMismatchError')throw error;}
    return null;
})()""")

internal class LeasedBrowserSink(private val sink: RandomAccessSink, private val lease: BrowserFileLease) : RandomAccessSink {
    private var closed = false
    override suspend fun size(): Long = sink.size()
    override suspend fun writeAt(position: Long, source: ByteArray, offset: Int, length: Int): Unit = sink.writeAt(position, source, offset, length)
    override suspend fun resize(size: Long): Unit = sink.resize(size)
    override suspend fun flush(): Unit = sink.flush()
    override suspend fun close() = withContext(NonCancellable) {
        if (closed) return@withContext
        closed = true
        var failure: Throwable? = null
        try { sink.close() } catch (error: Throwable) { failure = error }
        try { lease.release().await() } catch (error: Throwable) {
            val first = failure
            if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
        }
        failure?.let { throw it }
        Unit
    }
}
