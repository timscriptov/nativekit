@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.storage

import kotlinx.cinterop.*
import kotlinx.atomicfu.atomic
import platform.android.*

@RequiresOptIn("Only the SDK Android host initializes OS secure storage")
public annotation class AndroidSecretStorageHostApi
@AndroidSecretStorageHostApi
public object AndroidSecretStorage {
    /** Retains only one application-context helper and JavaVM per process, never the Activity. */
    public fun initialize(activity: COpaquePointer) {
        if(androidBridge.value!=null)return
        val native=activity.reinterpret<ANativeActivity>();val env=checkNotNull(native.pointed.env);val api=checkNotNull(env.pointed.value).pointed
        fun checked(){if(api.ExceptionCheck!!(env)!=0.toUByte()){api.ExceptionClear!!(env);throw SecretStoreException(SecretErrorCode.Unavailable,"Android secret system bridge is unavailable")}}
        check(api.PushLocalFrame!!(env,16)==0)
        var global:jobject?=null;var retained=false
        try { memScoped {
            val activityClass=api.GetObjectClass!!(env,native.pointed.clazz);checked()
            val loaderMethod=api.GetMethodID!!(env,activityClass,"getClassLoader".cstr.ptr,"()Ljava/lang/ClassLoader;".cstr.ptr);checked()
            val loader=api.CallObjectMethodA!!(env,native.pointed.clazz,loaderMethod,null);checked()
            val loaderClass=api.GetObjectClass!!(env,loader);checked()
            val load=api.GetMethodID!!(env,loaderClass,"loadClass".cstr.ptr,"(Ljava/lang/String;)Ljava/lang/Class;".cstr.ptr);checked()
            val args=allocArray<jvalue>(1);args[0].l=api.NewStringUTF!!(env,"com.mcal.storage.NativeKitSecrets".cstr.ptr);checked()
            val type:jclass?=api.CallObjectMethodA!!(env,loader,load,args)?.reinterpret();checked()
            val constructor=api.GetMethodID!!(env,type,"<init>".cstr.ptr,"(Landroid/content/Context;)V".cstr.ptr);checked()
            args[0].l=native.pointed.clazz;val local=api.NewObjectA!!(env,type,constructor,args);checked()
            val reference=api.NewGlobalRef!!(env,local);global=reference;checked()
            val methods=mapOf("get" to "(Ljava/lang/String;Ljava/lang/String;)[B","put" to "(Ljava/lang/String;Ljava/lang/String;[B)V","remove" to "(Ljava/lang/String;Ljava/lang/String;)Z","available" to "(Ljava/lang/String;)V","errorCode" to "()I").mapValues{(name,signature)->
                checkNotNull(api.GetMethodID!!(env,type,name.cstr.ptr,signature.cstr.ptr).also{checked()})
            }
            val bridge=AndroidSecretBridge(checkNotNull(native.pointed.vm),checkNotNull(reference),methods)
            retained=androidBridge.compareAndSet(null,bridge)
        } } finally { if(!retained)global?.let{api.DeleteGlobalRef!!(env,it)};api.PopLocalFrame!!(env,null) }
    }
}
private val androidBridge=atomic<AndroidSecretBridge?>(null)
internal actual fun openSecretDriver(applicationId: String): SecretDriver {
    val bridge=androidBridge.value ?: throw SecretStoreException(SecretErrorCode.Unavailable,"Android secure storage is not initialized by the SDK host")
    return object:SecretDriver {
        override val backend=SecretBackend.AndroidKeystore
        override fun available(){bridge.call(applicationId,"available",null,null)}
        override fun get(key:String):ByteArray?=bridge.call(applicationId,"get",key,null) as ByteArray?
        override fun put(key:String,value:ByteArray){bridge.call(applicationId,"put",key,value)}
        override fun remove(key:String):Boolean=bridge.call(applicationId,"remove",key,null) as Boolean
        override fun close(){}
    }
}
private class AndroidSecretBridge(private val vm:CPointer<JavaVMVar>,private val reference:jobject,private val methods:Map<String,jmethodID>) {
    fun call(app:String,method:String,key:String?,value:ByteArray?):Any?=memScoped {
        val invoke=checkNotNull(vm.pointed.value).pointed;val output=alloc<COpaquePointerVar>();output.value=null
        val state=invoke.GetEnv!!(vm,output.ptr,JNI_VERSION_1_6)
        val attached=state==JNI_EDETACHED
        // GetEnv exposes void**, whereas Android's AttachCurrentThread binding
        // exposes JNIEnv**; both write the same pointer-sized output slot.
        if(attached && invoke.AttachCurrentThread!!(vm,output.ptr.reinterpret(),null)!=JNI_OK || !attached && state!=JNI_OK)throw SecretStoreException(SecretErrorCode.Unavailable,"Cannot attach Android secure storage worker")
        val env=checkNotNull(output.value).reinterpret<JNIEnvVar>();val api=checkNotNull(env.pointed.value).pointed
        fun checked(){if(api.ExceptionCheck!!(env)!=0.toUByte()){api.ExceptionClear!!(env);throw SecretStoreException(SecretErrorCode.Platform,"Android secure storage system operation failed")}}
        var frame=false
        try {
            check(api.PushLocalFrame!!(env,16)==0);frame=true
            val args=allocArray<jvalue>(3);args[0].l=api.NewStringUTF!!(env,app.cstr.ptr);checked()
            if(key!=null){val utf16=key.toCharArray();val chars=allocArray<jcharVar>(utf16.size);utf16.forEachIndexed{index,char->chars[index]=char.code.toUShort()};args[1].l=api.NewString!!(env,chars,utf16.size);checked()}
            if(value!=null){val bytes=api.NewByteArray!!(env,value.size);checked();if(value.isNotEmpty())value.usePinned{api.SetByteArrayRegion!!(env,bytes,0,value.size,it.addressOf(0))};checked();args[2].l=bytes}
            var bytes:jbyteArray?=null;var removed=false
            when(method){"get"->{bytes=api.CallObjectMethodA!!(env,reference,methods.getValue(method),args)?.reinterpret();checked()}
                "remove"->{removed=api.CallBooleanMethodA!!(env,reference,methods.getValue(method),args)!=0.toUByte();checked()}
                else->{api.CallVoidMethodA!!(env,reference,methods.getValue(method),args);checked()}}
            val code=api.CallIntMethodA!!(env,reference,methods.getValue("errorCode"),null);checked()
            if(code!=0)throw SecretStoreException(when(code){2->SecretErrorCode.Unsupported;3->SecretErrorCode.Unavailable;4->SecretErrorCode.Locked;5->SecretErrorCode.PermissionDenied;6->SecretErrorCode.Corrupt;7->SecretErrorCode.Limit;else->SecretErrorCode.Platform},"Android OS-backed secure storage failed ($code)")
            if(method=="get"){if(bytes==null)return@memScoped null;val count=api.GetArrayLength!!(env,bytes);checked();if(count !in 0..2048)throw SecretStoreException(SecretErrorCode.Limit,"Android secret exceeds limit");return@memScoped ByteArray(count).also{if(count>0){it.usePinned{pin->api.GetByteArrayRegion!!(env,bytes,0,count,pin.addressOf(0))};checked();ByteArray(count).usePinned{pin->api.SetByteArrayRegion!!(env,bytes,0,count,pin.addressOf(0))};checked()}}}
            if(method=="remove")removed else null
        } finally { if(frame)api.PopLocalFrame!!(env,null);if(attached)invoke.DetachCurrentThread!!(vm) }
    }
}
