package com.mcal.zip

internal actual suspend fun platformZipRuntime(): ZipRuntime = WasmZipRuntime.load()
