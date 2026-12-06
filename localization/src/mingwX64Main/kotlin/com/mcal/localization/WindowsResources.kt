@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.localization

import kotlinx.cinterop.*
import platform.windows.*

internal actual fun readStringResource(directory:String?,name:String):String? {
    require(name in setOf("en.txt","ru.txt"))
    return memScoped {
        val executable=allocArray<UShortVar>(32768)
        val count=GetModuleFileNameW(null,executable,32768u)
        val folder=if(count in 1u..32767u)executable.toKStringFromUtf16().substringBeforeLast('\\')else "."
        val paths=if(directory!=null)listOf("$directory/$name")else listOf("$folder/resources/strings/$name","resources/strings/$name","localization/src/resources/$name")
        for(path in paths){
            val file=CreateFileW(path.wcstr.ptr,GENERIC_READ,FILE_SHARE_READ.toUInt(),null,OPEN_EXISTING.toUInt(),FILE_ATTRIBUTE_NORMAL.toUInt(),null)
            if(file==INVALID_HANDLE_VALUE)continue
            try {
                val length=alloc<LARGE_INTEGER>()
                check(GetFileSizeEx(file,length.ptr)!=0 && length.QuadPart in 1..4_194_304){"String resource size is invalid"}
                val bytes=ByteArray(length.QuadPart.toInt());val read=alloc<DWORDVar>()
                bytes.usePinned { check(ReadFile(file,it.addressOf(0),bytes.size.toUInt(),read.ptr,null)!=0 && read.value==bytes.size.toUInt()){"Incomplete string resource"} }
                return@memScoped bytes.decodeToString(throwOnInvalidSequence=true)
            }finally{CloseHandle(file)}
        }
        null
    }
}

public actual fun utcOffsetMinutes(epochMillis:Long):Int=memScoped {
    val ticks=(epochMillis+11644473600000L).toULong()*10000uL
    val input=alloc<FILETIME>();input.dwLowDateTime=ticks.toUInt();input.dwHighDateTime=(ticks shr 32).toUInt()
    val utc=alloc<SYSTEMTIME>();val local=alloc<SYSTEMTIME>();val result=alloc<FILETIME>()
    if(FileTimeToSystemTime(input.ptr,utc.ptr)==0 || SystemTimeToTzSpecificLocalTime(null,utc.ptr,local.ptr)==0 || SystemTimeToFileTime(local.ptr,result.ptr)==0)return@memScoped 0
    val shifted=(result.dwHighDateTime.toULong() shl 32) or result.dwLowDateTime.toULong()
    ((shifted.toLong()-ticks.toLong())/600000000L).toInt()
}
