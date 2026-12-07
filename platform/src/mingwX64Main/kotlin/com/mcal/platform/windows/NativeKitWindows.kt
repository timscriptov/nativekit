package com.mcal.platform.windows

import com.mcal.platform.NativeKitApplication
import com.mcal.platform.desktop.*
import com.mcal.rhi.WgpuBackend

/** SDK host options; application screens implement the common NativeKitApplication API. */
public data class WindowsWindowOptions(
    public val title: String = "NativeKit",
    public val width: Int = 1080,
    public val height: Int = 720,
    public val backend: WgpuBackend = WgpuBackend.Auto,
    public val software: Boolean = false,
    public val resourcesDirectory: String? = null,
    public val runtimePath: String? = null,
)

public object NativeKitWindows {
    /** Runs the SDK-owned window/event loop and awaits application cleanup on close. */
    public fun run(application: NativeKitApplication, options: WindowsWindowOptions = WindowsWindowOptions()) {
        DesktopRunner.run(application, DesktopWindowOptions(options.title, options.width, options.height,
            options.backend, options.software, options.resourcesDirectory, options.runtimePath))
    }
}
