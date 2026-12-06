@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
package com.mcal.io

import kotlinx.cinterop.*
import platform.android.ANativeActivity
import kotlin.concurrent.atomics.AtomicReference

/** SDK host integration. Application code uses FileSystem.applicationData from commonMain. */
@RequiresOptIn("Only the NativeKit Android host initializes process storage.")
public annotation class AndroidStorageHostApi

@AndroidStorageHostApi
public object AndroidStorage {
    /** Copies the NDK-provided app-private directory; retains no Activity or JNI references. */
    public fun initialize(activity: COpaquePointer) {
        val directory = activity.reinterpret<ANativeActivity>().pointed.internalDataPath?.toKString()
            ?.takeIf { it.startsWith('/') } ?: throw StorageUnavailableException("Android internal storage is unavailable")
        val old = androidStorageDirectory.load()
        check(old == null || old == directory) { "Android storage cannot change within the same process" }
        if (old == null) check(androidStorageDirectory.compareAndSet(null, directory) || androidStorageDirectory.load() == directory)
    }
}

private val androidStorageDirectory = AtomicReference<String?>(null)
internal actual fun applicationDataRoot(): String = androidStorageDirectory.load()?.let { "$it/nativekit" }
    ?: throw StorageUnavailableException("Android storage is not initialized by the application host")
