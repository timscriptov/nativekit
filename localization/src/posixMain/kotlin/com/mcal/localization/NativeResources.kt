@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.localization

import kotlinx.cinterop.*
import platform.posix.*

internal actual fun readStringResource(directory: String?, name: String): String? {
    require(name in setOf("ru.txt", "en.txt"))
    val paths = if (directory != null) listOf("$directory/$name") else listOf("resources/strings/$name", "localization/src/resources/$name", "../localization/src/resources/$name", "strings/$name")
    for (path in paths) {
        val file = fopen(path, "rb") ?: continue
        try {
            if (fseek(file, 0, SEEK_END) != 0) continue
            val length = ftell(file)
            require(length in 1..4_194_304) { "String resource size is invalid" }
            rewind(file)
            val bytes = ByteArray(length.toInt())
            val read = bytes.usePinned { fread(it.addressOf(0), 1.convert(), bytes.size.convert(), file) }
            require(read.toLong() == length.toLong()) { "Incomplete string resource" }
            return bytes.decodeToString(throwOnInvalidSequence = true)
        } finally { fclose(file) }
    }
    return null
}

public actual fun utcOffsetMinutes(epochMillis:Long):Int=memScoped {
    val seconds=alloc<time_tVar>();seconds.value=(epochMillis/1000).convert()
    val local=alloc<tm>();if(localtime_r(seconds.ptr,local.ptr)==null)return@memScoped 0
    val output=allocArray<ByteVar>(16);if(strftime(output,16u,"%z",local.ptr)==0uL)return@memScoped 0
    val zone=output.toKString();val sign=if(zone.startsWith('-'))-1 else 1
    sign*((zone.drop(1).take(2).toIntOrNull() ?: 0)*60+(zone.drop(3).take(2).toIntOrNull() ?: 0))
}
