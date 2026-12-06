# Application host

This module is under development and is not included in the published
`0.1.0-alpha.4` release.

Application code implements `NativeKitApplication` in `commonMain` and receives
an `ApplicationWindow`. The window supplies its UI scene, normalized input,
coroutine scope and lifecycle. Screens call `window.setContent { ... }`; they do
not implement a graphics canvas or handle Android NDK callbacks.

The Android host owns the NativeActivity window, Rust/wgpu surface, bundled font
engine, input queue and frame callbacks. It translates touch, mouse, trackpad,
physical keyboard and controller events into the shared input API. The scene
survives surface replacement. Native surfaces close synchronously when Android
destroys them; CPU font resources remain alive until cancelled application jobs
finish on the UI looper. Pending frame and coroutine callbacks retain the code
they execute after Activity destruction.

The application Gradle plugin is being verified separately. It will generate the
native launcher and package the matching runtime, fonts and licenses. The
`samples/hello` screen exercises the common application API; its current launcher
is an SDK template that will be replaced by plugin generation.

IME composition and software keyboard integration, system permission/result
callbacks, capture, WebView and the remaining system services are still pending.
Other platform launchers are also pending. Compiling a target does not establish
that these drivers exist.

The initial Android host and reference shared libraries have compiled for ARM64
and x86_64. The reference APK passed signature, native entrypoint, runtime/font
packaging and 16 KiB ELF alignment checks. Shared input/canvas/cache tests passed
on Linux. Physical Android device execution has not been verified.
