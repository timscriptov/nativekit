package com.mcal.platform.linux

import com.mcal.platform.NativeKitApplication
import com.mcal.platform.SystemServiceUnavailableException

internal actual fun runGtkHost(application: NativeKitApplication, options: LinuxWindowOptions, required: Boolean): Boolean {
    if (required) throw SystemServiceUnavailableException("This SDK build does not include the GTK host")
    return false
}
