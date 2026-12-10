package com.mcal.platform.macos

import com.mcal.platform.NativeKitApplication
import com.mcal.platform.desktop.*
import com.mcal.rhi.WgpuBackend

public data class MacOSWindowOptions(
    public val title: String = "NativeKit",
    public val width: Int = 1080,
    public val height: Int = 720,
    public val backend: WgpuBackend = WgpuBackend.Auto,
    public val software: Boolean = false,
    public val resourcesDirectory: String? = null,
    public val runtimePath: String? = null,
)

/** Invoked by the SDK-generated executable on the process main thread. */
public object NativeKitMacOS {
    public fun run(application: NativeKitApplication, options: MacOSWindowOptions = MacOSWindowOptions()) {
        DesktopRunner.run(application, DesktopWindowOptions(options.title, options.width, options.height,
            options.backend, options.software, options.resourcesDirectory, options.runtimePath))
    }
}
