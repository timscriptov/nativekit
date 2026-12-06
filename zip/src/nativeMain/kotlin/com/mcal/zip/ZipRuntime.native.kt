@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.zip

import kotlinx.cinterop.toKString
import platform.posix.getenv

internal actual suspend fun platformZipRuntime(): ZipRuntime = NativeZipRuntime.open(getenv("NATIVEKIT_RUNTIME_LIBRARY")?.toKString())
