package com.mcal.qr

internal actual suspend fun platformQrCodec(): QrCodec = WasmQrCodec.open()
