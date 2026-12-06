@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)
package com.mcal.sample

import com.mcal.platform.android.NativeKitAndroid
import kotlinx.cinterop.*
import platform.posix.size_t

// Launcher template; the forthcoming application plugin generates this boundary from the factory name.
@CName("ANativeActivity_onCreate")
fun nativeActivityOnCreate(activity: COpaquePointer?, state: COpaquePointer?, size: size_t) {
    if (activity != null) NativeKitAndroid.start(activity, HelloApplication())
}
