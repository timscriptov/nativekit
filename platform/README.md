# Application host

The Android host is published in `0.1.0-alpha.8`. The browser host is being developed on
the `browser-wgpu` branch and is not included in that release. Desktop/Apple
launchers and several system services remain under development.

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

The application Gradle plugin generates the native launcher and packages the
matching runtime, fonts and licenses. The standalone
[hello sample](../samples/hello) consumes the published SDK and contains only
common application source. See the [application setup](../README.md#android-application).

IME composition and software keyboard integration, system permission/result
callbacks, capture, WebView and the remaining system services are still pending.

`FileSystem.applicationData(applicationId)` uses the Android app-private system
directory. The host initializes it before `NativeKitApplication.create`, copying
the path without retaining Activity or JNI references. Screens use the common
I/O API and do not install a storage adapter.

The browser source host owns its DOM canvas, Rust/wgpu context, bundled font
engine, input bindings and native text editor. It uses the same
`NativeKitApplication.create(ApplicationWindow)` screen API as Android. It handles
resizing, visual viewport changes, IME composition, asynchronous clipboard
operations, visibility, pointer/keyboard/controller input and window teardown.
Closing waits for application coroutine cleanup before releasing fonts. WebGL
surface recovery preserves the scene and application state.

The versioned renderer archive is published, and its Maven resource classifier
is prepared for the next SDK release. Browser launcher generation and publication
of the SDK containing this host are still pending. A compiled target alone does not
establish that every OS integration exists.

The `0.1.0-alpha.6` host built a signed APK for ARM64 and x86_64 in a fresh
Maven-only application. Its signature, native entrypoints, runtime/font/license
packaging and 16 KiB alignment passed inspection. Shared input/canvas/cache
tests passed on Linux. Physical Android device execution has not been verified.
