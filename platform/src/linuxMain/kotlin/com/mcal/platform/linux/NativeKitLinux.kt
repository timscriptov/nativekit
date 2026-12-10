package com.mcal.platform.linux

import com.mcal.platform.NativeKitApplication
import com.mcal.platform.desktop.*
import com.mcal.rhi.WgpuBackend

/** SDL remains the published default until GTK input, IME and WebView gates are verified. */
public enum class LinuxHostBackend { SDL, Auto, GTK }

/** Host configuration for the generated launcher; application screens remain commonMain code. */
public data class LinuxWindowOptions(
    public val title: String = "NativeKit",
    public val width: Int = 1080,
    public val height: Int = 720,
    public val backend: WgpuBackend = WgpuBackend.Auto,
    public val software: Boolean = false,
    public val resourcesDirectory: String? = null,
    public val runtimePath: String? = null,
    public val hostBackend: LinuxHostBackend = LinuxHostBackend.SDL,
)

public object NativeKitLinux {
    /** Runs the SDK-owned window/event loop and awaits application cleanup on close. */
    public fun run(application: NativeKitApplication, options: LinuxWindowOptions = LinuxWindowOptions()) {
        require(options.width in 1..8192 && options.height in 1..8192)
        require('\u0000' !in options.title)
        DesktopRunner.exclusive {
            when (options.hostBackend) {
                LinuxHostBackend.SDL -> DesktopWindowHost(application, options.desktop()).run()
                LinuxHostBackend.GTK -> { runGtkHost(application, options, required = true); Unit }
                LinuxHostBackend.Auto -> {
                    if (!runGtkHost(application, options, required = false)) DesktopWindowHost(application, options.desktop()).run()
                    Unit
                }
            }
        }
    }
}

internal fun LinuxWindowOptions.desktop(): DesktopWindowOptions = DesktopWindowOptions(
    title, width, height, backend, software, resourcesDirectory, runtimePath,
)

/** Optional GTK helper runtime; explicit GTK fails if absent and Auto falls back before a window. */
internal expect fun runGtkHost(application: NativeKitApplication, options: LinuxWindowOptions, required: Boolean): Boolean
