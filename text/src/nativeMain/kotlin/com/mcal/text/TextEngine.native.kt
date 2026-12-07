@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class,kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
package com.mcal.text

import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt

internal actual suspend fun platformTextRuntime():TextRuntime {
    var acquired:TextRuntime?=null
    try { return withContext(Dispatchers.IO) {
        val library=openTextLibrary(configuredTextLibrary())
        try { NativeTextEngine.validateLibrary(library) }
        catch(error:Throwable){try{library.close()}catch(cleanup:Throwable){if(cleanup!==error)error.addSuppressed(cleanup)};throw error}
        NativeTextRuntime(SharedTextLibrary(library)).also { acquired=it }
    } }catch(error:Throwable){
        try{acquired?.close()}catch(cleanup:Throwable){if(cleanup!==error)error.addSuppressed(cleanup)}
        throw error
    }
}
internal expect fun configuredTextLibrary():String?

private class NativeTextRuntime(private val code:SharedTextLibrary):TextRuntime() {
    private val closed=AtomicBoolean(false)
    override fun createEngine(fonts:List<ByteArray>,locale:String):TextEngine {
        check(!closed.load()){ "Text runtime is closed" }
        val lease=code.retain()
        if(closed.load()){lease.close();error("Text runtime is closed")}
        return NativeTextEngine.withLibrary(lease,fonts,locale)
    }
    override fun close(){if(closed.compareAndSet(false,true))code.release()}
}
private class SharedTextLibrary(private val library:TextLibrary) {
    private val references=AtomicInt(1)
    fun retain():TextLibrary {
        while(true){
            val old=references.load();check(old>0){"Text runtime is closed"};check(old<Int.MAX_VALUE)
            if(references.compareAndSet(old,old+1))break
        }
        return object:TextLibrary {
            private var closed=false
            override fun symbol(name:String):COpaquePointer {check(!closed);return library.symbol(name)}
            override fun close(){if(!closed){closed=true;release()}}
        }
    }
    fun release(){if(references.fetchAndAdd(-1)==1)library.close()}
}
