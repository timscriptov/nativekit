@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.platform.browser

import com.mcal.platform.*
import kotlin.js.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.await
import kotlinx.coroutines.flow.receiveAsFlow
import org.khronos.webgl.*

internal class BrowserServices(rootId: String) : SystemServices by UnavailableSystemServices {
    private var closed = false
    private val pending = mutableSetOf<BrowserPicker>()
    private val drops = Channel<PickedFile>(32, onUndeliveredElement = { (it as BrowserPickedFile).dispose() })
    override val droppedFiles = drops.receiveAsFlow()
    private val dropBinding = bindDrops(rootId) { batch ->
        for (index in 0 until minOf(batch.count, 64)) {
            val file = BrowserPickedFile(batch.file(index))
            if (drops.trySend(file).isFailure) file.dispose()
        }
    }
    fun close() {
        if (closed) return
        closed = true
        dropBinding.close()
        pending.toList().forEach { it.cancel() }
        pending.clear()
        drops.cancel()
    }
    private fun checkOpen() { check(!closed) { "Window is closed" } }
    override suspend fun pickFiles(options: FilePickerOptions): List<PickedFile> {
        checkOpen()
        require(options.mediaTypes.all { it.isNotBlank() && ',' !in it && '\u0000' !in it })
        val picker = openPicker(options.multiple, options.mediaTypes.joinToString(","))
        pending.add(picker)
        try {
            val batch = picker.promise.await()
            if (closed) throw CancellationException("Window is closed")
            return (0 until batch.count).map { BrowserPickedFile(batch.file(it)) }
        } finally {
            pending.remove(picker)
            picker.cancel()
        }
    }
    override suspend fun requestPermission(permission: SystemPermission): PermissionStatus {
        checkOpen()
        val result = requestNotifications().await().toDouble().toInt()
        checkOpen()
        return when (result) {
            1 -> PermissionStatus.Granted
            2 -> PermissionStatus.Denied
            3 -> PermissionStatus.NotDetermined
            else -> PermissionStatus.Unavailable
        }
    }
    override suspend fun notify(notification: SystemNotification) {
        checkOpen()
        when (showNotification(notification.title, notification.body)) {
            1 -> return
            2 -> throw IllegalStateException("Notification permission has not been granted")
            else -> throw SystemServiceUnavailableException("Browser notifications are unavailable")
        }
    }
    override fun openUrl(url: String) {
        checkOpen()
        require(url.isNotBlank() && '\u0000' !in url) { "Invalid URL" }
        openBrowserUrl(url)
    }
}

private external interface BrowserFile : JsAny {
    val name: String
    val type: String
    val size: Double
    fun read(start: Double, end: Double): Promise<Int8Array>
    fun close()
}
private external interface BrowserFileBatch : JsAny {
    val count: Int
    fun file(index: Int): BrowserFile
}
private external interface BrowserPicker : JsAny {
    val promise: Promise<BrowserFileBatch>
    fun cancel()
}
private external interface BrowserDropBinding : JsAny { fun close() }

private class BrowserPickedFile(private val file: BrowserFile) : PickedFile {
    private var closed = false
    override val name: String = file.name
    override val mediaType: String? = file.type.ifBlank { null }
    fun dispose() { if (!closed) { closed = true; file.close() } }
    override suspend fun close() { dispose() }
    override suspend fun size(): Long { check(!closed); return file.size.toLong() }
    override suspend fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int): Int {
        check(!closed) { "File is closed" }
        require(offset >= 0 && length >= 0 && offset <= destination.size && length <= destination.size - offset)
        require(position >= 0 && position <= 9007199254740991L)
        if (length == 0) return 0
        val end = minOf(file.size, position.toDouble() + length.toDouble())
        if (position.toDouble() >= end) return -1
        val bytes = file.read(position.toDouble(), end).await().toByteArray()
        check(!closed) { "File is closed" }
        check(bytes.isNotEmpty() && bytes.size <= length)
        bytes.copyInto(destination, offset)
        return bytes.size
    }
}

private fun openPicker(multiple: Boolean, accept: String): BrowserPicker = js("""{
    const input=document.createElement('input');input.type='file';input.multiple=multiple;input.accept=accept;
    input.style.display='none';document.body.appendChild(input);
    let done=false,resolve;
    const wrap=f=>({name:f.name,type:f.type,size:f.size,
        read:(a,b)=>f.slice(a,b).arrayBuffer().then(v=>new Int8Array(v)),close(){f=null;}});
    const finish=files=>{if(done)return;done=true;input.remove();resolve({count:files.length,file:i=>wrap(files[i])});};
    const promise=new Promise(r=>resolve=r);
    input.addEventListener('change',()=>finish(Array.from(input.files||[])),{once:true});
    input.addEventListener('cancel',()=>finish([]),{once:true});
    try { input.click(); } catch(error) { input.remove(); throw error; }
    return {promise,cancel(){finish([]);}};
}""")
private fun bindDrops(rootId: String, deliver: (BrowserFileBatch) -> Unit): BrowserDropBinding = js("""{
    const root=document.getElementById(rootId);
    const drag=e=>{if(Array.from(e.dataTransfer?.types||[]).includes('Files'))e.preventDefault();};
    const drop=e=>{if(!e.dataTransfer?.files?.length)return;e.preventDefault();
        const files=Array.from(e.dataTransfer.files).slice(0,64);
        deliver({count:files.length,file:i=>{let f=files[i];return {name:f.name,type:f.type,size:f.size,
            read:(a,b)=>f.slice(a,b).arrayBuffer().then(v=>new Int8Array(v)),close(){f=null;}};}});};
    root.addEventListener('dragover',drag);root.addEventListener('drop',drop);
    return {close(){root.removeEventListener('dragover',drag);root.removeEventListener('drop',drop);}};
}""")

private fun requestNotifications(): Promise<JsNumber> = js("""{
    if(!('Notification' in globalThis)) return Promise.resolve(0);
    return Notification.requestPermission().then(p=>p==='granted'?1:p==='denied'?2:3);
}""")
private fun showNotification(title: String, body: String): Int = js("""{
    if(!('Notification' in globalThis))return 0;
    if(Notification.permission!=='granted')return 2;
    new Notification(title,{body});return 1;
}""")
private fun openBrowserUrl(url: String): Unit = js("""{
    const link=document.createElement('a');link.href=url;link.target='_blank';
    link.rel='noopener noreferrer';link.click();
}""")
