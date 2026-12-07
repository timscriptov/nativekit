package com.mcal.platform.linux

import com.mcal.platform.NativeKitApplication
import com.mcal.platform.desktop.*
import com.mcal.rhi.WgpuBackend

/** Host configuration for the generated launcher; application screens remain commonMain code. */
public data class LinuxWindowOptions(
    public val title: String = "NativeKit",
    public val width: Int = 1080,
    public val height: Int = 720,
    public val backend: WgpuBackend = WgpuBackend.Auto,
    public val software: Boolean = false,
    public val resourcesDirectory: String? = null,
    public val runtimePath: String? = null,
)

public object NativeKitLinux {
    /** Runs the SDK-owned window/event loop and awaits application cleanup on close. */
    public fun run(application: NativeKitApplication, options: LinuxWindowOptions = LinuxWindowOptions()) {
        DesktopRunner.run(application, options.desktop())
    }
}

internal fun LinuxWindowOptions.desktop(): DesktopWindowOptions = DesktopWindowOptions(
    title, width, height, backend, software, resourcesDirectory, runtimePath,
)
