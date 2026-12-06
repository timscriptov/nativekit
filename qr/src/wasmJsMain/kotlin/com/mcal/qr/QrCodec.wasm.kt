package com.mcal.qr

internal actual suspend fun platformQrCodec(): QrCodec = WasmQrCodec.open()
internal actual suspend fun platformQrRuntime(): QrRuntime = WasmQrRuntime.load()
